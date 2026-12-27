"""Gathers the voices into data/voice, from which make_package.py makes the "voice" part.

    gradlew :guidance:test --tests *LimitFiguresTest*         (are all limits of the data in the list? If not it adds them: run it again)
    gradlew :guidance:test --tests *FixedSpeechTest*          (writes the list of sentences: guidance/build/clips.tsv)
    python tools/make_voice.py <folder with Kokoro v1.0, or data/voice/kokoro when it is there already>
        (to use more of the PC first run it several times at once with "lily 0/3", "lily 1/3", ... after the folder: each makes its share)
    gradlew :guidance:test --tests *FixedSpeechTest*          (is there a clip for each sentence?)

Needs sherpa-onnx 1.13.8 (the version in the app), numpy, and Cori (female.onnx, female.tokens.txt, female.txt) with
espeak-ng-data in data/voice already. Copies Kokoro (Lily and Daniel) and makes the ready-made clips with it: IMA ADPCM, read by
ClipBook.kt. Clips that are there already and whose sentence is still the same are kept, so a changed list takes little time.
Python because sherpa-onnx is ready for it here, and it only runs on the PC.
"""
import json
import re
import shutil
import sys
import time
from pathlib import Path

import numpy as np
import sherpa_onnx

APP = Path(__file__).resolve().parents[1]
OUT = APP.parent / "data/voice"
SPEAKERS = {"lily": 23, "daniel": 24}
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


def copy_kokoro(source: Path):
    folder = OUT / "kokoro"
    if source.resolve() == folder.resolve():  # it is there already, prepared
        return folder
    folder.mkdir(exist_ok=True)
    for name in ("model.onnx", "voices.bin", "tokens.txt", "LICENSE"):
        # Packages made earlier share these files (hard links): never written into, always replaced.
        (folder / name).unlink(missing_ok=True)
        shutil.copyfile(source / name, folder / name)
    # As it comes, "a" is always the letter. Here it is the word, and the letter is "ay": see Phrases.spelt.
    words = (source / "lexicon-gb-en.txt").read_text(encoding="utf8")
    words, n = re.subn(r"(?m)^a A$", "a \u0250\nay \u02c8 A", words)
    if n != 1:
        sys.exit("the word list is not as expected")
    (folder / "lexicon-gb-en.txt").unlink(missing_ok=True)
    (folder / "lexicon-gb-en.txt").write_text(words, encoding="utf8", newline="\n")
    return folder


def main():
    if sys.argv[1] == "talk":
        return talk_in_app(APP / "app/src/main/assets/clips")
    if sys.argv[1] == "cori":
        return cori_in_app([r.split("\t") for r in (APP / "guidance/build/clips.tsv").read_text(encoding="utf8").splitlines() if r])
    share = sys.argv[2:4]
    k = OUT / "kokoro" if share else copy_kokoro(Path(sys.argv[1]))
    rows = [r.split("\t") for r in (APP / "guidance/build/clips.tsv").read_text(encoding="utf8").splitlines() if r]
    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
        kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(model=str(k / "model.onnx"), voices=str(k / "voices.bin"), tokens=str(k / "tokens.txt"),
                                                       data_dir=str(OUT / "espeak-ng-data"), lexicon=str(k / "lexicon-gb-en.txt")), num_threads=1 if share else 4)))
    clips = OUT / "clips"
    clips.mkdir(exist_ok=True)
    # What the clips were made from, with the sound as made; not part of the package.
    work = OUT.parent / "voice-work"
    for voice, sid in SPEAKERS.items():
        if share and voice != share[0]:
            continue
        part, parts = map(int, share[1].split("/")) if share else (0, 1)
        (work / voice).mkdir(parents=True, exist_ok=True)
        list_file = work / voice / f"made{part if share else ''}.json"
        made = {}
        for file in (work / voice).glob("made*.json"):
            made.update(json.loads(file.read_text(encoding="utf8")))
        began, new = time.time(), 0
        sounds = {}
        for i, (key, text) in enumerate(rows):
            if i % parts != part:
                continue
            file = work / voice / (re.sub(r"\W+", "-", key) + ".npy")
            if made.get(key) != text or not file.exists():
                a = tts.generate(text, sid=sid, speed=1.0)
                x = np.array(a.samples, dtype=np.float32)
                loud = np.flatnonzero(np.abs(x) > QUIET)
                if len(loud) == 0:
                    sys.exit(f"{voice}: nothing to hear of {text!r}")
                x = x[max(0, loud[0] - a.sample_rate // 50):loud[-1] + a.sample_rate // 25]
                np.save(file, x)
                made[key] = text
                new += 1
                rate = a.sample_rate
                if new % 100 == 0:
                    list_file.write_text(json.dumps(made), encoding="utf8")
                    print(f"{voice}: {i + 1} of {len(rows)}, {time.time() - began:.0f} s", flush=True)
            sounds[key] = np.load(file)
        list_file.write_text(json.dumps(made), encoding="utf8")
        if share:
            return
        # One factor for the whole voice, so that the pieces of a sentence fit together.
        voiced = np.concatenate(list(sounds.values()))
        voiced = voiced[np.abs(voiced) > 0.02]
        gain = round(float(LOUD / np.sqrt(np.mean(voiced ** 2))), 3)
        rate = tts.sample_rate
        write(clips, voice, sounds, gain, rate)
    cori(rows, clips)


# Left out of Cori's clips, which are in the app: figures of limits and charges. There is a shorter sentence without them.
FIGURES = re.compile(r"\b(feet|tonnes?|inch(es)?|metres (high|wide|long))\b.*|£|\bpounds?\b|\bpence\b|limit .*\d")


# Hands-free speech, as in TalkModel.kt. A question ends in "?", which stays in the key.
PROMPTS = ["Please say yes or no.", "Sorry, I didn't catch that. Please say it again.", "Sorry, I didn't catch that.", "OK, nothing has changed.", "Shall I go there?",
           "Shall I add it as a stop?", "Shall I change the destination?", "Is that right?", "Cancel the route?", "Route cancelled.", "Where would you like to go?",
           "I can't find one near here.", "I can't find one near there.", "What are you looking for?", "Say a kind of place, a shop, an address or a town.", "In which area?",
           "Say a town, or nearest.", "Which town?", "Which one?", "Say its name, or nearest.", "Which street, and what number?"]
# The kinds of places, as the search data calls them: "Car park. In which area?"
PROMPTS += [t + "." for t in ("Campsite", "Motorhome services", "Tyres", "Garage", "Car parts", "Fuel", "LPG", "EV charging", "Car park", "Toilets", "Cafe", "Fast food", "Restaurant", "Pub",
                              "Hotel", "Supermarket", "Convenience store", "Cash machine", "Bank", "Post office", "Pharmacy", "Hospital", "Doctor", "Dentist", "Vet", "Police station", "DIY",
                              "Outdoor shop", "Car wash", "Motorway services", "Picnic site", "Viewpoint", "Attraction", "Railway station", "Airport", "Golf course", "School", "Church", "Recycling centre")]


def cori_in_app(rows):
    """What guidance says, for devices too slow to make it when it is due: app/src/main/assets/clips.

    python tools/make_voice.py cori"""
    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(vits=sherpa_onnx.OfflineTtsVitsModelConfig(
        model=str(OUT / "female.onnx"), tokens=str(OUT / "female.tokens.txt"), data_dir=str(OUT / "espeak-ng-data")), num_threads=4)))
    sounds = {}
    for key, text in rows:
        if FIGURES.search(text):
            continue
        a = tts.generate(re.sub(r"\bay\b", "A", text), sid=0, speed=1.0)
        x = np.array(a.samples, dtype=np.float32)
        loud = np.flatnonzero(np.abs(x) > QUIET)
        # This voice's loudness differs from one sentence to the next: each is made alike.
        x = x[max(0, loud[0] - a.sample_rate // 50):loud[-1] + a.sample_rate // 25]
        voiced = x[np.abs(x) > 0.02]
        sounds[key] = x * float(LOUD / np.sqrt(np.mean(voiced ** 2)))
    for text in PROMPTS:
        a = tts.generate(text, sid=0, speed=1.0)
        x = np.array(a.samples, dtype=np.float32)
        loud = np.flatnonzero(np.abs(x) > QUIET)
        x = x[max(0, loud[0] - a.sample_rate // 50):loud[-1] + a.sample_rate // 25]
        voiced = x[np.abs(x) > 0.02]
        sounds[text.rstrip(".,;").lower()] = x * float(LOUD / np.sqrt(np.mean(voiced ** 2)))
    folder = APP / "app/src/main/assets/clips"
    folder.mkdir(parents=True, exist_ok=True)
    write(folder, "cori", sounds, 1.0, a.sample_rate)
    talk_in_app(folder)


def talk_in_app(folder):
    """The hands-free questions by Lily and Daniel: their other clips come with the voices, which need not be installed again for these."""
    k = OUT / "kokoro"
    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(
        kokoro=sherpa_onnx.OfflineTtsKokoroModelConfig(model=str(k / "model.onnx"), voices=str(k / "voices.bin"), tokens=str(k / "tokens.txt"),
                                                       data_dir=str(OUT / "espeak-ng-data"), lexicon=str(k / "lexicon-gb-en.txt")), num_threads=4)))
    for voice, sid in SPEAKERS.items():
        sounds = {}
        for text in PROMPTS:
            x = np.array(tts.generate(text, sid=sid, speed=1.0).samples, dtype=np.float32)
            loud = np.flatnonzero(np.abs(x) > QUIET)
            x = x[max(0, loud[0] - tts.sample_rate // 50):loud[-1] + tts.sample_rate // 25]
            voiced = x[np.abs(x) > 0.02]
            sounds[text.rstrip(".,;").lower()] = x * float(LOUD / np.sqrt(np.mean(voiced ** 2)))
        write(folder, f"{voice}-talk", sounds, 1.0, tts.sample_rate)


def cori(rows, clips):
    """Only the sample for Settings: most of what this voice says is in the app, see cori_in_app."""
    text = next(text for key, text in rows if key.startswith("in a quarter of a mile, at the roundabout"))
    key = next(key for key, t in rows if t == text)
    tts = sherpa_onnx.OfflineTts(sherpa_onnx.OfflineTtsConfig(model=sherpa_onnx.OfflineTtsModelConfig(vits=sherpa_onnx.OfflineTtsVitsModelConfig(
        model=str(OUT / "female.onnx"), tokens=str(OUT / "female.tokens.txt"), data_dir=str(OUT / "espeak-ng-data")))))
    a = tts.generate(text.replace(" ay ", " A "), sid=0, speed=1.0)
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
