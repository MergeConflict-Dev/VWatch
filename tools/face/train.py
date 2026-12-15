"""
Train the on-phone face model on FairFace (CC BY 4.0) and export it to ONNX. One small
network answers two questions per face: male or female, and which age band.

FairFace: Karkkainen & Joo, "FairFace: Face Attribute Dataset for Balanced Race, Gender,
and Age", WACV 2021. https://github.com/joojs/fairface  Licence: CC BY 4.0 (attribution).

Data: the Hugging Face mirror HuggingFaceM4/FairFace, config "0.25" (face box + 25% margin),
downloaded as parquet into --data. The app crops the ML Kit face box with the same 25% margin.

Usage (GPU strongly recommended):
    python train.py --data C:/path/to/parquet --out C:/path/to/runs/run1 --pretrained

Outputs in --out:
  model.onnx    input "image": 1x3xSxS RGB floats 0..1
                output "male_prob": [1], P(male)
                output "age_probs": [1, 5], P(band) for BANDS below
  metrics.json  accuracy overall, per group, per age, on small faces, and when the model is sure
"""
import argparse
import io
import json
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
# The app reports these bands. FairFace's 9 age groups are trained on, then summed into bands.
BANDS = ["under_20", "20_29", "30_39", "40_49", "50_plus"]
AGE_TO_BAND = np.array([0, 0, 0, 1, 2, 3, 4, 4, 4])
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
    def __init__(self, images, male, age, tf):
        self.images, self.male, self.age, self.tf = images, male, age, tf

    def __len__(self):
        return len(self.images)

    def __getitem__(self, i):
        img = Image.open(io.BytesIO(self.images[i])).convert("RGB")
        return self.tf(img), self.male[i], int(self.age[i])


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
    """MobileNetV3-Small with normalisation inside, so the app feeds plain RGB 0..1.
    Output: 1 male logit + 9 age-group logits."""

    def __init__(self, pretrained: bool):
        super().__init__()
        weights = models.MobileNet_V3_Small_Weights.IMAGENET1K_V1 if pretrained else None
        net = models.mobilenet_v3_small(weights=weights)
        net.classifier[-1] = nn.Linear(net.classifier[-1].in_features, 1 + len(AGES))
        self.net = net
        self.register_buffer("mean", torch.tensor(MEAN).view(1, 3, 1, 1))
        self.register_buffer("std", torch.tensor(STD).view(1, 3, 1, 1))

    def forward(self, x):
        out = self.net((x - self.mean) / self.std)
        return out[:, 0], out[:, 1:]


class Exported(nn.Module):
    """What the phone runs: P(male) and P(age band)."""

    def __init__(self, m: Classifier):
        super().__init__()
        self.m = m
        to_band = torch.zeros(len(AGES), len(BANDS))
        to_band[torch.arange(len(AGES)), torch.from_numpy(AGE_TO_BAND)] = 1
        self.register_buffer("to_band", to_band)

    def forward(self, image):
        male, age = self.m(image)
        return torch.sigmoid(male), torch.softmax(age, dim=1) @ self.to_band


def decode(images, male, age, size, small=None):
    """Validation images as one uint8 tensor, decoded once, in this process: on Windows, loader
    workers started while the training workers are alive have hung at the end of a run."""
    tf = transforms.Compose([transforms_for(size, False, small), transforms.ConvertImageDtype(torch.uint8)])
    ds = Faces(images, male, age, tf)
    return torch.stack([ds[i][0] for i in range(len(ds))])


@torch.no_grad()
def predict(model, x_uint8, device, batch=1024):
    """Returns P(male) [N] and P(band) [N, 5]."""
    exported = Exported(model).to(device).eval()
    pm, pb = [], []
    for i in range(0, len(x_uint8), batch):
        m, b = exported(x_uint8[i:i + batch].to(device).float() / 255)
        pm.append(m.float().cpu())
        pb.append(b.float().cpu())
    return torch.cat(pm).numpy(), torch.cat(pb).numpy()


def gender_report(p, male, race, age, unsure=(0.30, 0.70)):
    pred = (p >= 0.5).astype(np.float32)
    ok = pred == male
    sure = (p < unsure[0]) | (p > unsure[1])
    return {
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


def age_report(pb, race, age, sure_at=(0.4, 0.5, 0.6, 0.7)):
    band = AGE_TO_BAND[age]
    pred = pb.argmax(1)
    ok = pred == band
    near = np.abs(pred - band) <= 1
    conf = pb.max(1)
    confusion = np.zeros((len(BANDS), len(BANDS)), int)
    np.add.at(confusion, (band, pred), 1)
    return {
        "bands": BANDS,
        "accuracy": float(ok.mean()),
        "within_one_band": float(near.mean()),
        "by_true_band": {BANDS[i]: float(ok[band == i].mean()) for i in range(len(BANDS))},
        "by_race": {RACES[i]: float(ok[race == i].mean()) for i in range(len(RACES))},
        "when_sure": {f"{t:.1f}": {"share": float((conf >= t).mean()),
                                   "accuracy": float(ok[conf >= t].mean()) if (conf >= t).any() else None,
                                   "indian_accuracy": float(ok[(conf >= t) & (race == 1)].mean())
                                   if ((conf >= t) & (race == 1)).any() else None}
                      for t in sure_at},
        "confusion_rows_true_cols_predicted": confusion.tolist(),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--data", required=True, type=Path)
    ap.add_argument("--out", required=True, type=Path)
    ap.add_argument("--size", type=int, default=96)
    ap.add_argument("--epochs", type=int, default=20)
    ap.add_argument("--batch", type=int, default=256)
    ap.add_argument("--lr", type=float, default=None)
    ap.add_argument("--age-weight", type=float, default=0.5, help="weight of the age loss against the gender loss")
    ap.add_argument("--pretrained", action="store_true", help="start from ImageNet weights")
    ap.add_argument("--seed", type=int, default=7)
    args = ap.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    random.seed(args.seed)
    torch.manual_seed(args.seed)
    device = "cuda" if torch.cuda.is_available() else "cpu"

    tr_img, tr_male, _, tr_age = load_split(args.data, "train")
    va_img, va_male, va_race, va_age = load_split(args.data, "validation")
    va_x = decode(va_img, va_male, va_age, args.size)
    va_band = AGE_TO_BAND[va_age]
    print(f"train {len(tr_img)}  validation {len(va_img)}  male share {tr_male.mean():.3f}  device {device}")

    model = Classifier(args.pretrained).to(device)
    lr = args.lr or (5e-4 if args.pretrained else 2e-3)
    opt = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=0.05)
    loader = DataLoader(Faces(tr_img, tr_male, tr_age, transforms_for(args.size, True)), batch_size=args.batch,
                        shuffle=True, num_workers=min(8, os.cpu_count() or 4), persistent_workers=True, drop_last=True)
    steps = args.epochs * len(loader)
    sched = torch.optim.lr_scheduler.OneCycleLR(opt, max_lr=lr, total_steps=steps, pct_start=0.1)
    scaler = torch.amp.GradScaler(enabled=device == "cuda")

    best, history = -1.0, []
    for epoch in range(args.epochs):
        model.train()
        t0, total, n = time.time(), 0.0, 0
        for x, y, a in loader:
            x = x.to(device, non_blocking=True)
            y, a = y.to(device, non_blocking=True), a.to(device, non_blocking=True)
            with torch.autocast(device, enabled=device == "cuda"):
                male, age = model(x)
                # mild label smoothing: FairFace labels are judged from appearance, not ground truth
                loss = F.binary_cross_entropy_with_logits(male, y * 0.96 + 0.02)
                # age groups are fuzzy at the edges (29 vs 30), so smooth more
                loss = loss + args.age_weight * F.cross_entropy(age, a, label_smoothing=0.1)
            opt.zero_grad(set_to_none=True)
            scaler.scale(loss).backward()
            scaler.step(opt)
            scaler.update()
            sched.step()
            total += loss.item() * len(y)
            n += len(y)
        model.eval()
        pm, pb = predict(model, va_x, device)
        g_acc = float(((pm >= 0.5) == va_male).mean())
        b_acc = float((pb.argmax(1) == va_band).mean())
        history.append({"epoch": epoch + 1, "loss": total / n, "gender_accuracy": g_acc, "band_accuracy": b_acc})
        print(f"epoch {epoch + 1:2d}  loss {total / n:.4f}  gender {g_acc:.4f}  age band {b_acc:.4f}  "
              f"{time.time() - t0:.0f}s", flush=True)
        if g_acc + b_acc > best:
            best = g_acc + b_acc
            torch.save(model.state_dict(), args.out / "best.pt")

    del loader  # stop the training workers before evaluating
    model.load_state_dict(torch.load(args.out / "best.pt", map_location=device))
    model.eval()

    def both(x):
        pm, pb = predict(model, x, device)
        return {"gender": gender_report(pm, va_male, va_race, va_age), "age": age_report(pb, va_race, va_age)}

    metrics = {
        "size": args.size, "pretrained": args.pretrained, "epochs": args.epochs, "age_weight": args.age_weight,
        "history": history,
        "full_size": both(va_x),
        # The crop is the face plus 25% each side (1.5x), so a 48 px face is a 72 px crop.
        "face_48px": both(decode(va_img, va_male, va_age, args.size, 72)),
        "face_32px": both(decode(va_img, va_male, va_age, args.size, 48)),
    }
    (args.out / "metrics.json").write_text(json.dumps(metrics, indent=2))

    exported = Exported(model.cpu().float()).eval()
    dummy = torch.rand(1, 3, args.size, args.size)
    torch.onnx.export(exported, dummy, str(args.out / "model.onnx"), input_names=["image"],
                      output_names=["male_prob", "age_probs"], opset_version=17, dynamo=False)
    for k in ("full_size", "face_48px", "face_32px"):
        g, a = metrics[k]["gender"], metrics[k]["age"]
        print(f"{k:10s} gender {g['accuracy']:.3f}  age band {a['accuracy']:.3f}  within one band {a['within_one_band']:.3f}")
    print("age band by race:", json.dumps(metrics["full_size"]["age"]["by_race"], indent=2))


if __name__ == "__main__":
    main()
