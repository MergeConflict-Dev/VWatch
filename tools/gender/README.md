# Male / female model

`train.py` trains the small model the app uses to estimate male or female from a face, then exports it as `model.onnx`. The app ships it as [app/src/main/assets/gender.onnx](../../app/src/main/assets/gender.onnx) and runs it on the phone with ONNX Runtime. Nothing leaves the phone except the final per-person result.

## Model

- MobileNetV3-Small with one output: the probability that the face is male.
- Input: a 96×96 RGB face crop, values 0..1. The crop is the ML Kit face box widened by 50% (25% on each side), which matches how FairFace's `0.25` images were cut.
- Training adds blur, low resolution, rotation, colour and grey-scale changes, so the model holds up on small, soft faces seen from a bag.

## Data and credit

Trained on **FairFace** (Kärkkäinen and Joo, *FairFace: Face Attribute Dataset for Balanced Race, Gender, and Age*, WACV 2021, [github.com/joojs/fairface](https://github.com/joojs/fairface)), licensed [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). FairFace is balanced across seven groups, including Indian, which is why it was chosen over celebrity datasets. Credit must stay with the model wherever it ships.

Its labels are binary and annotated from appearance. The model therefore estimates how a face looks, not how a person identifies, and it should be reported as an estimate.

## Retrain

On a machine with an NVIDIA GPU (an RTX 4050 takes about 15 to 25 minutes):

```bash
python -m venv .venv
.venv/Scripts/pip install torch torchvision --index-url https://download.pytorch.org/whl/cu126
.venv/Scripts/pip install -r tools/gender/requirements.txt

# FairFace parquet files (about 560 MB) from the Hugging Face mirror, config 0.25
mkdir data && cd data
for f in train-00000-of-00002-d405faba4f4b9b85 train-00001-of-00002-dd3cb68164727418 validation-00000-of-00001-951dbd63c8724ee1; do
  curl -L -o $f.parquet https://huggingface.co/datasets/HuggingFaceM4/FairFace/resolve/main/0.25/$f.parquet
done
cd ..

.venv/Scripts/python tools/gender/train.py --data data --out runs/run1 --pretrained
cp runs/run1/model.onnx app/src/main/assets/gender.onnx
```

`metrics.json` in the run folder reports accuracy on the FairFace validation set: overall, per group, per age, on faces shrunk to 48 and 32 pixels, and how often the model is sure enough to answer (outside 0.30 to 0.70, the app's thresholds in [Config.kt](../../app/src/main/java/com/vwatch/audience/Config.kt)).

## Current model (15 December 2026)

Run `pre96`: 96 px input, ImageNet start, 20 epochs, 6 MB. Full numbers in [metrics.json](metrics.json). FairFace validation set, 10,954 faces, one frame per face:

| | All faces | Indian faces |
| --- | --- | --- |
| Accuracy, always answering | 89.6% | 90.7% |
| Accuracy when sure (outside 0.30–0.70) | 93.5% | 94.8% |
| Share of faces it is sure about | 89% | |
| Accuracy on a face 32 px wide | 88.8% | |

- Weakest groups: Black faces (84% always answering) and children under 10 (71–78%). Adults 20–59 are 93–95%.
- Among the faces it is sure about, the male share matches the true share (53%), so leaving out unsure faces does not tilt the male/female ratio.
- The app averages up to 5 readings per person before deciding, so per-person accuracy in the field should be at or above the one-frame figures. This still needs checking against a hand count in a real crowd.
