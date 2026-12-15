# Face model: male / female and age band

`train.py` trains the small model the app uses to estimate, for each face, male or female and an age band. It exports `model.onnx`, which the app ships as [app/src/main/assets/face_model.onnx](../../app/src/main/assets/face_model.onnx) and runs on the phone with ONNX Runtime. Nothing leaves the phone except the final per-person result.

## Model

- MobileNetV3-Small, 6 MB, one run per face for both answers (2–15 ms on a phone).
- Input: a 96×96 RGB face crop, values 0..1. The crop is the ML Kit face box widened by 50% (25% on each side), which matches how FairFace's `0.25` images were cut.
- Outputs: `male_prob` (the probability the face is male) and `age_probs` (the probability of each band: under 20, 20–29, 30–39, 40–49, 50+). Age is trained on FairFace's 9 age groups and summed into these 5 bands.
- Training adds blur, low resolution, rotation, colour and grey-scale changes, so the model holds up on small, soft faces seen from a bag.

## Data and credit

Trained on **FairFace** (Kärkkäinen and Joo, *FairFace: Face Attribute Dataset for Balanced Race, Gender, and Age*, WACV 2021, [github.com/joojs/fairface](https://github.com/joojs/fairface)), licensed [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Credit must stay with the model wherever it ships.

FairFace is not an Indian dataset. It is balanced across seven groups, one of them Indian (about 14% of its 86,744 training faces), which is why it was chosen over the usual mostly-white datasets. Results for Indian faces are reported separately below. Its labels are judged from appearance: the model estimates how a face looks, not how a person identifies or their real age, and results should be reported as estimates.

## Current model (15 December 2026)

Run `face96`: 96 px input, ImageNet start, 20 epochs. Full numbers in [metrics.json](metrics.json). FairFace validation set, 10,954 faces, one frame per face.

| | All faces | Indian faces | Face 32 px wide |
| --- | --- | --- | --- |
| Male/female, always answering | 89.9% | 91.8% | 89.5% |
| Male/female when sure (outside 0.30–0.70) | 93.5% (on 89% of faces) | 96.0% | |
| Age band exactly right | 60.4% | 60.5% | 60.0% |
| Age band right or one band off | 93.0% | | 92.3% |

- Male/female is weakest on Black faces (85%) and on children under 10 (72–78%). Adults 20–59 are 93–94%.
- Age is good at the ends and weak in the middle. The right band is picked for 78% of under-20s, 70% of 20–29, 74% of 50+, but only 38% of 30–39 and 28% of 40–49; a 30–39 face is most often called 20–29.

## How the app turns readings into counts

- **Male/female:** up to 5 readings per person are averaged; the person is counted male at 0.70 or above, female at 0.30 or below, and "not estimated" in between. Among the faces the model is sure about, the male share matches the true share (53%), so dropping unsure faces does not tilt the ratio.
- **Age:** counting only confident answers would wreck the mix, because confident answers are mostly the youngest and oldest. Instead each person's 5 averaged band probabilities are uploaded and the dashboard adds them up, so a person who is 60% "30–39" and 40% "20–29" adds 0.6 and 0.4. On the validation set this tracks the true mix within about 3 points:

| Band | True mix | Confident answers only (≥ 0.5) | Sum of probabilities (what the app uses) |
| --- | --- | --- | --- |
| Under 20 | 25.0% | 35.3% | 25.9% |
| 20–29 | 30.1% | 40.9% | 28.3% |
| 30–39 | 21.3% | 5.9% | 19.4% |
| 40–49 | 12.4% | 2.0% | 11.9% |
| 50+ | 11.3% | 15.9% | 14.5% |

Faces shrunk to 48 px; Indian faces alone give the same picture (true 25.5 / 25.3 / 23.0 / 13.1 / 13.1, summed 26.4 / 24.9 / 19.8 / 13.0 / 15.9). Age is therefore a crowd-level figure. A single person's band is kept in the logs only for reference.

Both still need checking against a hand count in a real crowd: FairFace photos are sharper and better lit than a bag camera on the street.

## Retrain

On a machine with an NVIDIA GPU (an RTX 4050 takes about 25 minutes):

```bash
python -m venv .venv
.venv/Scripts/pip install torch torchvision --index-url https://download.pytorch.org/whl/cu126
.venv/Scripts/pip install -r tools/face/requirements.txt

# FairFace parquet files (about 560 MB) from the Hugging Face mirror, config 0.25
mkdir data && cd data
for f in train-00000-of-00002-d405faba4f4b9b85 train-00001-of-00002-dd3cb68164727418 validation-00000-of-00001-951dbd63c8724ee1; do
  curl -L -o $f.parquet https://huggingface.co/datasets/HuggingFaceM4/FairFace/resolve/main/0.25/$f.parquet
done
cd ..

.venv/Scripts/python tools/face/train.py --data data --out runs/run1 --pretrained
cp runs/run1/model.onnx app/src/main/assets/face_model.onnx
```

The app checks at load that the model gives 5 age bands; if a retrained model changes the bands, change `Config.AGE_BANDS` in the app and `AGE_BANDS` in the backend to match.
