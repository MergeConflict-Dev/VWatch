"""
Train the on-phone male/female classifier on FairFace (CC BY 4.0) and export it to ONNX.

FairFace: Karkkainen & Joo, "FairFace: Face Attribute Dataset for Balanced Race, Gender,
and Age", WACV 2021. https://github.com/joojs/fairface  Licence: CC BY 4.0 (attribution).

Data: the Hugging Face mirror HuggingFaceM4/FairFace, config "0.25" (face box + 25% margin),
downloaded as parquet into --data. The app crops the ML Kit face box with the same 25% margin.

Usage (GPU strongly recommended):
    python train.py --data C:/path/to/parquet --out C:/path/to/runs/run1 [--pretrained]

Outputs in --out: model.onnx (input "image": 1x3xSxS RGB floats 0..1; output "male_prob"),
metrics.json (accuracy overall, per race, per age, on small faces, and with an "unsure" band).
"""
import argparse
import io
import json
import math
import os
import random
import time
from pathlib import Path

import numpy as np
import pyarrow.parquet as pq
import torch
import torch.nn as nn
import torch.nn.functional as F
from PIL import Image, ImageFilter
from torch.utils.data import DataLoader, Dataset
from torchvision import models, transforms

RACES = ["East Asian", "Indian", "Black", "White", "Middle Eastern", "Latino_Hispanic", "Southeast Asian"]
AGES = ["0-2", "3-9", "10-19", "20-29", "30-39", "40-49", "50-59", "60-69", "70+"]
MEAN = [0.485, 0.456, 0.406]
STD = [0.229, 0.224, 0.225]


def load_split(data_dir: Path, prefix: str):
    """Image bytes and labels; FairFace gender is 0 = Male, 1 = Female."""
    images, gender, race, age = [], [], [], []
    for f in sorted(data_dir.glob(f"{prefix}-*.parquet")):
        t = pq.read_table(f, columns=["image", "gender", "race", "age"]).to_pydict()
        images += [img["bytes"] for img in t["image"]]
        gender += t["gender"]
        race += t["race"]
        age += t["age"]
    male = [1 if g == 0 else 0 for g in gender]
    return Packed(images, data_dir / f"{prefix}.packed"), np.array(male, np.float32), np.array(race), np.array(age)


class Packed:
    """All JPEGs of a split in one memory-mapped file. On Windows each loader worker gets
    a pickled copy of the dataset; this pickles as a file path, and the workers share the
    file through the OS cache instead of holding 500 MB each."""

    def __init__(self, blobs, path: Path):
        self.ends = np.cumsum([len(b) for b in blobs])
        self.path = str(path)
        if not path.exists() or path.stat().st_size != int(self.ends[-1]):
            tmp = path.with_suffix(".tmp")
            with open(tmp, "wb") as f:
                for b in blobs:
                    f.write(b)
            tmp.replace(path)
        self.data = None

    def __getstate__(self):
        return {"ends": self.ends, "path": self.path, "data": None}

    def __len__(self):
        return len(self.ends)

    def __getitem__(self, i):
        if self.data is None:
            self.data = np.memmap(self.path, np.uint8, mode="r")
        start = self.ends[i - 1] if i else 0
        return self.data[start:self.ends[i]].tobytes()


class LowRes:
    """Shrink to a random small size and back: faces in a crowd are often 30-60 px."""

    def __init__(self, p: float, size: int):
        self.p, self.size = p, size

    def __call__(self, img: Image.Image) -> Image.Image:
        if random.random() >= self.p:
            return img
        s = random.randint(18, self.size)
        return img.resize((s, s), Image.BILINEAR).resize(img.size, Image.BILINEAR)


class Blur:
    def __init__(self, p: float):
        self.p = p

    def __call__(self, img: Image.Image) -> Image.Image:
        if random.random() >= self.p:
            return img
        return img.filter(ImageFilter.GaussianBlur(radius=random.uniform(0.5, 2.0)))


class Faces(Dataset):
    def __init__(self, images, male, tf):
        self.images, self.male, self.tf = images, male, tf

    def __len__(self):
        return len(self.images)

    def __getitem__(self, i):
        img = Image.open(io.BytesIO(self.images[i])).convert("RGB")
        return self.tf(img), self.male[i]


def transforms_for(size: int, train: bool, small: int | None = None):
    if train:
        return transforms.Compose([
            transforms.RandomResizedCrop(size, scale=(0.75, 1.0), ratio=(0.9, 1.1)),
            transforms.RandomHorizontalFlip(),
            transforms.RandomRotation(15),
            transforms.ColorJitter(0.5, 0.4, 0.3, 0.05),
            transforms.RandomGrayscale(0.1),
            Blur(0.2),
            LowRes(0.5, size),
            transforms.ToTensor(),
        ])
    steps = [transforms.Resize(size)]
    if small:  # evaluate as if the face were only `small` pixels wide in the camera frame
        steps = [transforms.Resize(small), transforms.Resize(size)]
    return transforms.Compose(steps + [transforms.ToTensor()])


class Classifier(nn.Module):
    """MobileNetV3-Small with normalisation inside, so the app feeds plain RGB 0..1."""

    def __init__(self, pretrained: bool):
        super().__init__()
        weights = models.MobileNet_V3_Small_Weights.IMAGENET1K_V1 if pretrained else None
        net = models.mobilenet_v3_small(weights=weights)
        net.classifier[-1] = nn.Linear(net.classifier[-1].in_features, 1)
        self.net = net
        self.register_buffer("mean", torch.tensor(MEAN).view(1, 3, 1, 1))
        self.register_buffer("std", torch.tensor(STD).view(1, 3, 1, 1))

    def forward(self, x):  # logit of "male"
        return self.net((x - self.mean) / self.std).squeeze(1)


class Exported(nn.Module):
    def __init__(self, m: Classifier):
        super().__init__()
        self.m = m

    def forward(self, image):
        return torch.sigmoid(self.m(image))


def decode(images, male, size, small=None):
    """Validation images as one uint8 tensor, decoded once: workers are slow to start on Windows."""
    ds = Faces(images, male, transforms.Compose([transforms_for(size, False, small), transforms.ConvertImageDtype(torch.uint8)]))
    return torch.cat([x for x, _ in DataLoader(ds, batch_size=512, num_workers=8)])


@torch.no_grad()
def predict(model, x_uint8, device, batch=1024):
    out = []
    for i in range(0, len(x_uint8), batch):
        x = x_uint8[i:i + batch].to(device).float() / 255
        out.append(torch.sigmoid(model(x)).float().cpu())
    return torch.cat(out).numpy()


def report(p, male, race, age, unsure=(0.30, 0.70)):
    pred = (p >= 0.5).astype(np.float32)
    ok = pred == male
    sure = (p < unsure[0]) | (p > unsure[1])
    r = {
        "accuracy": float(ok.mean()),
        "accuracy_when_sure": float(ok[sure].mean()) if sure.any() else None,
        "share_sure": float(sure.mean()),
        "unsure_band": list(unsure),
        "male_recall": float(ok[male == 1].mean()),
        "female_recall": float(ok[male == 0].mean()),
        "by_race": {RACES[i]: float(ok[race == i].mean()) for i in range(len(RACES))},
        "by_race_when_sure": {RACES[i]: float(ok[(race == i) & sure].mean()) for i in range(len(RACES))},
        "by_age": {AGES[i]: float(ok[age == i].mean()) for i in range(len(AGES)) if (age == i).any()},
    }
    return r


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--size", type=int, default=96)
    ap.add_argument("--epochs", type=int, default=20)
    ap.add_argument("--batch", type=int, default=256)
    ap.add_argument("--lr", type=float, default=None)
    ap.add_argument("--pretrained", action="store_true", help="start from ImageNet weights")
    ap.add_argument("--seed", type=int, default=7)
    args = ap.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    random.seed(args.seed)
    torch.manual_seed(args.seed)
    device = "cuda" if torch.cuda.is_available() else "cpu"

    tr_img, tr_male, _, _ = load_split(args.data, "train")
    va_img, va_male, va_race, va_age = load_split(args.data, "validation")
    va_x = decode(va_img, va_male, args.size)
    print(f"train {len(tr_img)}  validation {len(va_img)}  male share {tr_male.mean():.3f}  device {device}")

    model = Classifier(args.pretrained).to(device)
    lr = args.lr or (5e-4 if args.pretrained else 2e-3)
    opt = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=0.05)
    loader = DataLoader(Faces(tr_img, tr_male, transforms_for(args.size, True)), batch_size=args.batch,
                        shuffle=True, num_workers=min(12, os.cpu_count() or 4), persistent_workers=True, drop_last=True)
    steps = args.epochs * len(loader)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=lr, total_steps=steps, pct_start=0.1)
    scaler = torch.amp.GradScaler(enabled=device == "cuda")

    best, history = 0.0, []
    for epoch in range(args.epochs):
        model.train()
        t0, total, n = time.time(), 0.0, 0
        for x, y in loader:
            x, y = x.to(device, non_blocking=True), y.to(device, non_blocking=True)
            with torch.autocast(device, enabled=device == "cuda"):
                # mild label smoothing: FairFace labels are perceived gender, not ground truth
                loss = F.binary_cross_entropy_with_logits(model(x), y * 0.96 + 0.02)
            opt.zero_grad(set_to_none=True)
            scaler.scale(loss).backward()
            scaler.step(opt)
            scaler.update()
            sched.step()
            total += loss.item() * len(y)
            n += len(y)
        model.eval()
        p = predict(model, va_x, device)
        acc = float(((p >= 0.5) == va_male).mean())
        history.append({"epoch": epoch + 1, "loss": total / n, "val_accuracy": acc})
        print(f"epoch {epoch + 1:2d}  loss {total / n:.4f}  val acc {acc:.4f}  {time.time() - t0:.0f}s", flush=True)
        if acc > best:
            best = acc
            torch.save(model.state_dict(), args.out / "best.pt")

    model.load_state_dict(torch.load(args.out / "best.pt", map_location=device))
    model.eval()
    metrics = {
        "size": args.size, "pretrained": args.pretrained, "epochs": args.epochs, "history": history,
        "full_size": report(predict(model, va_x, device), va_male, va_race, va_age),
        # The crop is the face plus 25% each side (1.5x), so a 48 px face is a 72 px crop.
        "face_48px": report(predict(model, decode(va_img, va_male, args.size, 72), device), va_male, va_race, va_age),
        "face_32px": report(predict(model, decode(va_img, va_male, args.size, 48), device), va_male, va_race, va_age),
    }
    (args.out / "metrics.json").write_text(json.dumps(metrics, indent=2))

    exported = Exported(model.cpu().float()).eval()
    dummy = torch.rand(1, 3, args.size, args.size)
    torch.onnx.export(exported, dummy, str(args.out / "model.onnx"), input_names=["image"],
                      output_names=["male_prob"], opset_version=17, dynamo=False)
    print(json.dumps({k: metrics[k]["accuracy"] for k in ("full_size", "face_48px", "face_32px")}, indent=2))
    print("by race:", json.dumps(metrics["full_size"]["by_race"], indent=2))


if __name__ == "__main__":
    main()
