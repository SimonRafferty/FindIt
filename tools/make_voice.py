"""Makes the sound of the ready-made clips; pack_voice.py then packs them into data/voice.

    gradlew :guidance:test --tests *LimitFiguresTest*         (are all limits of the data in the list? If not it adds them: run it again)
    gradlew :guidance:test --tests *FixedSpeechTest*          (writes the list of sentences: guidance/build/clips.tsv)
    python tools/make_voice.py <voice> [0/3]                  (one of SPEAKERS; to use more of the PC run it several times at once with 0/3, 1/3, 2/3)
    python tools/make_voice.py cori                           (Cori's clips, which are in the app)
    python tools/pack_voice.py                                (what the app gets: see there)

Needs sherpa-onnx 1.13.8 (the version in the app), numpy, and the voices as they were published in data/voice-work/full: kokoro/ and
female.onnx. Their small forms in data/voice are for the devices only. Sound that is there already and whose sentence is still the same
is kept, so a changed list takes little time. Python because sherpa-onnx is ready for it here, and it only runs on the PC.
"""
import json
import re
import sys
import time
from pathlib import Path

import numpy as np
import sherpa_onnx

APP = Path(__file__).resolve().parents[1]
OUT = APP.parent / "data/voice"
FULL = APP.parent / "data/voice-work/full"
# All the British ones of Kokoro v1.0, which has 54.
SPEAKERS = {"alice": 20, "emma": 21, "isabella": 22, "lily": 23, "daniel": 24, "fable": 25, "george": 26, "lewis": 27}
QUIET = 0.006
LOUD = 0.12  # of the voiced parts, for both alike

STEPS = [7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230,
         253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660,
         4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767]
MOVES = [-1, -1, -1, -1, 2, 4, 6, 8]


def adpcm(samples) -> bytes:
    value = step = 0
    codes = bytearray()
    for s in samples.tolist():
        size = STEPS[step]
        d = s - value
        code = 8 if d < 0 else 0
        d = abs(d)
        change = size >> 3
        if d >= size:
            code |= 4
            d -= size
            change += size
        if d >= size >> 1:
            code |= 2
            d -= size >> 1
            change += size >> 1
        if d >= size >> 2:
            code |= 1
            change += size >> 2
        value = max(-32768, value - change) if code & 8 else min(32767, value + change)
        step = min(88, max(0, step + MOVES[code & 7]))
        codes.append(code)
    if len(codes) % 2:
        codes.append(0)
    return bytes(a | b << 4 for a, b in zip(codes[::2], codes[1::2]))


def rows_of_list():
    return [r.split("\t") for r in (APP / "guidance/build/clips.tsv").read_text(encoding="utf8").splitlines() if r]


def key_of(prompt):
    return prompt.rstrip(".,;").lower()


def cut(samples, rate):
    x = np.array(samples, dtype=np.float32)
    loud = np.flatnonzero(np.abs(x) > QUIET)
    if len(loud) == 0:
        sys.exit("nothing to hear")
    return x[max(0, loud[0] - rate // 50):loud[-1] + rate // 25]


def file_of(key):
    return re.sub(r"\W+", "-", key) + ".npy"


def main():
    rows = rows_of_list()
    if sys.argv[1] == "cori":
        return cori_in_app(rows)
    voice, share = sys.argv[1], sys.argv[2:3]
    part, parts = map(int, share[0].split("/")) if share else (0, 1)
    texts = {key: text for key, text in rows} | {key_of(t): t for t in PROMPTS}
    if len({file_of(k) for k in texts}) != len(texts):
        sys.exit("two sentences would have the same file")
    k = FULL / "kokoro"
    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
        kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(model=str(k / "model.onnx"), voices=str(k / "voices.bin"), tokens=str(k / "tokens.txt"),
                                                       data_dir=str(OUT / "espeak-ng-data"), lexicon=str(k / "lexicon-gb-en.txt"), lang="en"), num_threads=1 if share else 4)))
    # "en" is British for the engine. Without it, it gives them American sounds.
    work = OUT.parent / "voice-work/british" / voice
    work.mkdir(parents=True, exist_ok=True)
    list_file = work / f"made{part if share else ''}.json"
    # What each was made from, as it was spoken.
    made = {}
    for file in work.glob("made*.json"):
        made.update(json.loads(file.read_text(encoding="utf8")))
    began, new = time.time(), 0
    for i, (key, text) in enumerate(texts.items()):
        file, said = work / file_of(key), british(text)
        if i % parts != part or made.get(key) == said and file.exists():
            continue
        np.save(file, cut(tts.generate(said, sid=SPEAKERS[voice], speed=1.0).samples, tts.sample_rate))
        made[key] = said
        new += 1
        if new % 100 == 0:
            list_file.write_text(json.dumps(made), encoding="utf8")
            print(f"{voice} {part}: {i + 1} of {len(texts)}, {time.time() - began:.0f} s", flush=True)
    list_file.write_text(json.dumps(made), encoding="utf8")
    print(f"{voice} {part}: {new} made, {time.time() - began:.0f} s", flush=True)


# Left out of Cori's clips, which are in the app: figures of limits and charges. There is a shorter sentence without them.
FIGURES = re.compile(r"\b(feet|tonnes?|inch(es)?|metres (high|wide|long))\b.*|£|\bpounds?\b|\bpence\b|limit .*\d")


# Hands-free speech, as in TalkModel.kt. A question ends in "?", which stays in the key.
PROMPTS = ["Please say yes or no.", "Sorry, I didn't catch that. Please say it again.", "Sorry, I didn't catch that.", "OK, nothing has changed.", "Shall I go there?",
           "Shall I add it as a stop?", "Shall I change the destination?", "Is that right?", "Cancel the route?", "Route cancelled.", "Where would you like to go?",
           "I can't find one near here.", "I can't find one near there.", "What are you looking for?", "Say a kind of place, a shop, an address or a town.", "In which area?",
           "Say a town, or nearest.", "Which town?", "Which one?", "Say its name, or nearest.", "Which street, and what number?"]
# A quicker way on the drive: TripModel.offer. Numbers in words, as Phrases.aloud has them: five to sixty.
ONES = "one two three four five six seven eight nine".split()
COUNTED = (ONES + "ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split()
           + [t + e for t in ("twenty", "thirty", "forty", "fifty") for e in [""] + ["-" + o for o in ONES]] + ["sixty"])[4:]
PROMPTS += ["Congestion ahead.", "There is a quicker way.", "Re-routing can save more than an hour.", "Would you like me to re-route?", "Re-routing.", "OK, staying on this route.",
            "It's too late for that turn.", "I'll look again."] + [f"Re-routing can save {n} minutes." for n in COUNTED]
# The kinds of places, as the search data calls them: "Car park. In which area?"
PROMPTS += [t + "." for t in ("Campsite", "Motorhome services", "Tyres", "Garage", "Car parts", "Fuel", "LPG", "EV charging", "Car park", "Toilets", "Cafe", "Fast food", "Restaurant", "Pub",
                              "Hotel", "Supermarket", "Convenience store", "Cash machine", "Bank", "Post office", "Pharmacy", "Hospital", "Doctor", "Dentist", "Vet", "Police station", "DIY",
                              "Outdoor shop", "Car wash", "Motorway services", "Picnic site", "Viewpoint", "Attraction", "Railway station", "Airport", "Golf course", "School", "Church", "Recycling centre")]


def british(text):
    """Route is said "root" (the owner's wish). Kokoro says "rout", whatever its word list has. As Phrases.british."""
    text = re.sub(r"\b([Rr])e-?(?=rout(e|es|ed|ing)\b)", r"\1ee-", text)  # not "ray"
    return re.sub(r"\b([Rr])out(e|es|ed|ing)\b", lambda m: m[1] + "oot" + {"e": "", "es": "s"}.get(m[2], m[2]), text)


def cori_in_app(rows):
    """What guidance says, for devices too slow to make it when it is due: app/src/main/assets/clips.

    python tools/make_voice.py cori"""
    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(vits=sherpa_onnx.OfflineTtsVitsModelConfig(
        model=str(FULL / "female.onnx"), tokens=str(OUT / "female.tokens.txt"), data_dir=str(OUT / "espeak-ng-data")), num_threads=4)))
    sounds = {}
    for key, text in rows:
        if FIGURES.search(text):
            continue
        a = tts.generate(british(text), sid=0, speed=1.0)
        x = np.array(a.samples, dtype=np.float32)
        loud = np.flatnonzero(np.abs(x) > QUIET)
        # This voice's loudness differs from one sentence to the next: each is made alike.
        x = x[max(0, loud[0] - a.sample_rate // 50):loud[-1] + a.sample_rate // 25]
        voiced = x[np.abs(x) > 0.02]
        sounds[key] = x * float(LOUD / np.sqrt(np.mean(voiced ** 2)))
    for text in PROMPTS:
        a = tts.generate(british(text), sid=0, speed=1.0)
        x = np.array(a.samples, dtype=np.float32)
        loud = np.flatnonzero(np.abs(x) > QUIET)
        x = x[max(0, loud[0] - a.sample_rate // 50):loud[-1] + a.sample_rate // 25]
        voiced = x[np.abs(x) > 0.02]
        sounds[text.rstrip(".,;").lower()] = x * float(LOUD / np.sqrt(np.mean(voiced ** 2)))
    folder = APP / "app/src/main/assets/clips"
    folder.mkdir(parents=True, exist_ok=True)
    write(folder, "cori", sounds, 1.0, a.sample_rate)
    clips = OUT / "clips"
    clips.mkdir(exist_ok=True)
    cori(rows, clips)


def cori(rows, clips):
    """Only the sample for Settings: most of what this voice says is in the app, see cori_in_app."""
    text = next(text for key, text in rows if key.startswith("in a quarter of a mile, at the roundabout"))
    key = next(key for key, t in rows if t == text)
    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(vits=sherpa_onnx.OfflineTtsVitsModelConfig(
        model=str(FULL / "female.onnx"), tokens=str(OUT / "female.tokens.txt"), data_dir=str(OUT / "espeak-ng-data")))))
    a = tts.generate(text, sid=0, speed=1.0)
    x = np.array(a.samples, dtype=np.float32)
    write(clips, "cori", {key: x}, round(float(0.9 / np.abs(x).max()), 3), a.sample_rate)


def write(clips, voice, sounds, gain, rate):
    for kind in ("bin", "tsv"):  # hard links to them may be in an earlier package
        (clips / f"{voice}.{kind}").unlink(missing_ok=True)
    index, at = [f"FindIt clips 1\t{rate}\t{gain}"], 0
    with open(clips / f"{voice}.bin", "wb") as f:
        for key, x in sounds.items():
            data = adpcm((np.clip(x * gain, -0.98, 0.98) * 32767).astype(np.int32))
            index.append(f"{key}\t{at}\t{len(x)}")
            f.write(data)
            at += len(data)
    (clips / f"{voice}.tsv").write_text("\n".join(index) + "\n", encoding="utf8", newline="\n")
    print(f"{voice}: {len(sounds)} clips, {sum(map(len, sounds.values())) / rate / 60:.1f} minutes, {at / 1e6:.1f} MB, gain {gain}", flush=True)


if __name__ == "__main__":
    main()
