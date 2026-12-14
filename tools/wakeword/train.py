"""Trening słowa budzącego „DeskMate” (opis: README.md).

Wynik:
  android/app/src/main/assets/wake/deskmate.json        – wagi klasyfikatora + próg + przykład testowy
  android/app/src/main/assets/wake/melspectrogram.tflite – cechy openWakeWord (Apache 2.0)
  android/app/src/main/assets/wake/embedding_model.tflite
  tools/wakeword/raport.md                              – skuteczność i fałszywe alarmy

python train.py [--fast]   (--fast: mało danych, do sprawdzenia, że wszystko działa)
"""
import argparse
import glob
import json
import os
import random
import shutil
import time
import urllib.request
import wave
from multiprocessing import Pool

import numpy as np
from scipy.signal import fftconvolve, resample_poly

ROOT = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(ROOT, "..", ".."))
ASSETS = os.path.join(REPO, "android", "app", "src", "main", "assets", "wake")
CACHE = os.path.join(ROOT, ".cache")
SR = 16000
CLIP = 32000  # 2 s → dokładnie 16 odcisków openWakeWord

HF = "https://huggingface.co/rhasspy/piper-voices/resolve/v1.0.0/"
VOICES = {
    # nazwa: (ścieżka, język)
    "pl_gosia": ("pl/pl_PL/gosia/medium/pl_PL-gosia-medium", "pl"),
    "pl_darkman": ("pl/pl_PL/darkman/medium/pl_PL-darkman-medium", "pl"),
    "pl_mc_speech": ("pl/pl_PL/mc_speech/medium/pl_PL-mc_speech-medium", "pl"),
    "en_libritts": ("en/en_US/libritts_r/medium/en_US-libritts_r-medium", "en"),
    "en_lessac": ("en/en_US/lessac/medium/en_US-lessac-medium", "en"),
    "en_amy": ("en/en_US/amy/medium/en_US-amy-medium", "en"),
    "en_alan": ("en/en_GB/alan/medium/en_GB-alan-medium", "en"),
}
OWW_RELEASE = "https://github.com/dscripka/openWakeWord/releases/download/v0.5.1/"

POSITIVE = {
    "pl": ["Deskmejt", "Desk mejt", "Deskmejt!", "Deskmejt?", "Deskmejt.", "Hej, deskmejt", "Hej deskmejt!", "Deskmejcie"],
    "en": ["DeskMate", "Desk mate", "Deskmate!", "Deskmate?", "Hey, DeskMate", "Hey Deskmate!", "DeskMate."],
}
# Słowa podobne – twarde negatywy
CONFUSABLE = {
    "pl": ["deska", "desce", "deskę", "deskorolka", "mejl", "mejla", "Mateusz", "mate", "maty", "test", "testy", "deszcz",
           "dzieci", "desktop", "dekstop", "dzisiaj", "teściowa", "Mietek", "meta", "dość", "deser", "deski mają",
           "wyślij mejla", "dzięki mate", "masz", "mamy", "deklaracja", "dekret", "Desmond", "este", "este mate"],
    "en": ["desk", "mate", "make", "desktop", "test", "this mate", "desk lamp", "dismay", "estimate", "deck mate",
           "best mate", "classmate", "checkmate", "desk chair", "my mate", "the desk", "this make", "dismayed"],
}
PL_WORDS = """jak co gdzie kiedy dlaczego dobrze dzień dobry dziękuję proszę tak nie może jutro dzisiaj wczoraj teraz
zaraz potem wieczorem rano kawa herbata obiad kolacja śniadanie praca komputer telefon ekran okno drzwi pokój kuchnia
łazienka samochód rower pogoda deszcz słońce wiatr zimno ciepło muzyka film książka gazeta wiadomości sklep zakupy
pieniądze bank rachunek spotkanie kalendarz godzina minuta sekunda tydzień miesiąc rok poniedziałek wtorek środa
czwartek piątek sobota niedziela włącz wyłącz światło lampa głośniej ciszej szybciej wolniej mama tata dzieci pies kot
kolega koleżanka szef projekt drukarka wydruk plik folder program aplikacja internet strona poczta list paczka kurier
woda chleb masło ser mleko jabłko pomidor ziemniaki makaron ryż mięso kurczak zupa sałatka ciasto lody czekolada
zadzwoń napisz przeczytaj powiedz pokaż sprawdź znajdź zapisz wyślij otwórz zamknij zacznij skończ czekaj idź wracaj
bardzo trochę dużo mało wszystko nic ktoś coś zawsze nigdy czasem często znowu jeszcze już tylko też ale albo więc
bo żeby jeśli kiedyś wszędzie nigdzie tutaj tam blisko daleko wysoko nisko szybko wolno głośno cicho ładnie brzydko""".split()
EN_WORDS = """what where when why how good morning thank you please yes no maybe tomorrow today yesterday now later
evening coffee tea dinner lunch breakfast work computer phone screen window door room kitchen car bike weather rain
sun wind cold warm music movie book news shop money bank meeting calendar hour minute week month year monday friday
turn on off light lamp louder quieter faster slower mom dad kids dog cat friend boss project printer file folder
program app internet page mail package water bread butter cheese milk apple soup cake chocolate call write read say
show check find save send open close start finish wait go back very little much all nothing someone something always
never sometimes often again still already only also but or so because if here there near far high low fast slow""".split()


def log(msg):
    print(time.strftime("%H:%M:%S"), msg, flush=True)


def download(url, path):
    if os.path.exists(path) and os.path.getsize(path) > 0:
        return path
    os.makedirs(os.path.dirname(path), exist_ok=True)
    log(f"pobieram {url}")
    urllib.request.urlretrieve(url, path + ".part")
    os.replace(path + ".part", path)
    return path


def get_voices():
    out = {}
    for name, (p, lang) in VOICES.items():
        try:
            onnx = download(HF + p + ".onnx", os.path.join(CACHE, "voices", os.path.basename(p) + ".onnx"))
            download(HF + p + ".onnx.json", onnx + ".json")
            out[name] = (onnx, lang)
        except Exception as e:  # jeden głos mniej to nie problem
            log(f"głos {name} niedostępny: {e}")
    if not out:
        raise SystemExit("Brak głosów Piper")
    return out


# --- synteza (procesy równoległe) ------------------------------------------------

_voices = {}


def _worker_init(voices):
    from piper.voice import PiperVoice

    for name, (onnx, _) in voices.items():
        _voices[name] = PiperVoice.load(onnx, config_path=onnx + ".json")


def _synth(job):
    name, text, seed = job
    rng = random.Random(seed)
    v = _voices[name]
    n_spk = getattr(v.config, "num_speakers", 1) or 1
    spk = rng.randrange(n_spk) if n_spk > 1 else None
    raw = b"".join(
        v.synthesize_stream_raw(
            text,
            speaker_id=spk,
            length_scale=rng.uniform(0.8, 1.35),
            noise_scale=rng.uniform(0.45, 0.9),
            noise_w=rng.uniform(0.5, 1.0),
        )
    )
    x = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    sr = v.config.sample_rate
    if sr != SR:
        g = np.gcd(SR, sr)
        x = resample_poly(x, SR // g, sr // g).astype(np.float32)
    # przytnij ciszę na brzegach
    idx = np.where(np.abs(x) > 0.02)[0]
    if len(idx) > 0:
        x = x[max(0, idx[0] - 800): idx[-1] + 800]
    return x


def synth_many(voices, jobs, procs):
    with Pool(procs, initializer=_worker_init, initargs=(voices,)) as pool:
        return pool.map(_synth, jobs, chunksize=8)


# --- augmentacja ------------------------------------------------------------------


def noise(n, rng):
    kind = rng.choice(["white", "pink", "brown", "hum"])
    w = np.random.default_rng(rng.randrange(1 << 30)).standard_normal(n).astype(np.float32)
    if kind == "pink":
        f = np.fft.rfft(w)
        f /= np.sqrt(np.arange(1, len(f) + 1))
        w = np.fft.irfft(f, n).astype(np.float32)
    elif kind == "brown":
        w = np.cumsum(w)
        w -= np.convolve(w, np.ones(400) / 400, mode="same")
    elif kind == "hum":
        t = np.arange(n) / SR
        w = 0.3 * w + np.sin(2 * np.pi * rng.choice([50, 100]) * t)
    return (w / (np.std(w) + 1e-9)).astype(np.float32)


def reverb(x, rng):
    rt = rng.uniform(0.08, 0.5)
    n = int(rt * SR)
    ir = np.random.default_rng(rng.randrange(1 << 30)).standard_normal(n) * np.exp(-6.9 * np.arange(n) / n)
    ir[0] = 1.0
    y = fftconvolve(x, ir)[: len(x)]
    return (y / (np.max(np.abs(y)) + 1e-9) * np.max(np.abs(x))).astype(np.float32)


def place(word, rng, end_from, end_to, length=CLIP):
    """Wstawia dźwięk tak, żeby kończył się między end_from a end_to (próbki od końca okna)."""
    clip = np.zeros(length, dtype=np.float32)
    w = word[-length:]
    end = length - rng.randint(end_from, end_to)
    if end > length:  # koniec za oknem: dźwięk urwany na końcu okna
        w = w[: max(0, len(w) - (end - length))]
        end = length
    start = end - len(w)
    if start < 0:
        w = w[-start:]
        start = 0
    clip[start:start + len(w)] = w
    return clip


def finish(clip, rng):
    if rng.random() < 0.5:
        clip = reverb(clip, rng)
    speech_rms = np.sqrt(np.mean(clip[np.abs(clip) > 0.01] ** 2)) if np.any(np.abs(clip) > 0.01) else 0.05
    snr = rng.uniform(5, 35)
    clip = clip + noise(len(clip), rng) * speech_rms / (10 ** (snr / 20))
    gain = 10 ** (rng.uniform(-14, 2) / 20)
    clip = np.clip(clip * gain / (np.max(np.abs(clip)) + 1e-9) * 0.8, -1, 1)
    return (clip * 32767).astype(np.int16)


def load_recordings(folder):
    out = []
    for p in sorted(glob.glob(os.path.join(ROOT, "nagrania", folder, "*.wav"))):
        with wave.open(p) as w:
            if w.getframerate() != SR or w.getnchannels() != 1:
                log(f"pomijam {p}: potrzebne 16 kHz mono")
                continue
            out.append(np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16).astype(np.float32) / 32768.0)
    return out


# --- główny przebieg -------------------------------------------------------------


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--fast", action="store_true")
    ap.add_argument("--procs", type=int, default=os.cpu_count() or 2)
    args = ap.parse_args()
    rng = random.Random(1234)
    n_pos, n_neg, n_conf = (200, 300, 100) if args.fast else (3000, 5000, 1500)

    voices = get_voices()
    names = list(voices)
    weights = [6 if n == "en_libritts" else 1.5 if voices[n][1] == "pl" else 1 for n in names]

    def pick_voice():
        return rng.choices(names, weights)[0]

    # 1. przykłady pozytywne
    jobs = []
    for i in range(n_pos):
        v = pick_voice()
        jobs.append((v, rng.choice(POSITIVE[voices[v][1]]), rng.randrange(1 << 30)))
    log(f"synteza: {len(jobs)} pozytywnych")
    pos_words = synth_many(voices, jobs, args.procs) + load_recordings("pozytywne") * 20

    # 2. negatywne: zdania, słowa podobne
    jobs = []
    for i in range(n_neg):
        v = pick_voice()
        lang = voices[v][1]
        vocab = PL_WORDS if lang == "pl" else EN_WORDS
        jobs.append((v, " ".join(rng.choice(vocab) for _ in range(rng.randint(1, 7))), rng.randrange(1 << 30)))
    for i in range(n_conf):
        v = pick_voice()
        jobs.append((v, rng.choice(CONFUSABLE[voices[v][1]]), rng.randrange(1 << 30)))
    log(f"synteza: {len(jobs)} negatywnych")
    neg_words = synth_many(voices, jobs, args.procs) + load_recordings("negatywne") * 5

    # 3. okna 2 s
    pos = [finish(place(w, rng, 800, 4000), rng) for w in pos_words if len(w) > 2000]
    neg = []
    for w in neg_words:
        if len(w) < 1000:
            continue
        # zdanie kończy się gdziekolwiek w oknie albo za nim (urwane w połowie)
        neg.append(finish(place(w, rng, -len(w) // 2, CLIP // 2), rng))
    for w in pos_words[: len(pos_words) // 3]:
        # ucięte „Desk…” – bez końcówki słowa
        cut = w[: int(len(w) * rng.uniform(0.3, 0.6))]
        neg.append(finish(place(cut, rng, 800, 6000), rng))
    for _ in range(len(neg) // 6):
        neg.append(finish(np.zeros(CLIP, dtype=np.float32) + 1e-3, rng))
    log(f"okna: {len(pos)} pozytywnych, {len(neg)} negatywnych")

    # 4. cechy openWakeWord
    import openwakeword
    from openwakeword.utils import AudioFeatures, download_models

    download_models(model_names=["alexa"])  # dociąga też modele cech (melspektrogram, odciski)
    feats = AudioFeatures(inference_framework="onnx", ncpu=args.procs)

    def embed(clips):
        out = []
        for k in range(0, len(clips), 512):
            out.append(feats.embed_clips(np.stack(clips[k:k + 512]), batch_size=128, ncpu=args.procs))
        e = np.concatenate(out)
        return e[:, -16:, :].reshape(len(clips), -1).astype(np.float32)

    log("odciski dźwięku…")
    Xp, Xn = embed(pos), embed(neg)
    X = np.concatenate([Xp, Xn])
    y = np.concatenate([np.ones(len(Xp)), np.zeros(len(Xn))])

    # 5. klasyfikator
    from sklearn.model_selection import train_test_split
    from sklearn.neural_network import MLPClassifier
    from sklearn.preprocessing import StandardScaler

    Xtr, Xva, ytr, yva = train_test_split(X, y, test_size=0.2, random_state=7, stratify=y)
    scaler = StandardScaler().fit(Xtr)
    clf = MLPClassifier(hidden_layer_sizes=(64, 32), alpha=1e-3, batch_size=256, learning_rate_init=1e-3,
                        max_iter=300, early_stopping=True, n_iter_no_change=15, random_state=7)
    log("trening…")
    clf.fit(scaler.transform(Xtr), ytr)
    p = clf.predict_proba(scaler.transform(Xva))[:, 1]
    pn, pp = p[yva == 0], p[yva == 1]
    thr = float(min(0.95, max(0.5, np.quantile(pn, 0.998))))
    recall = float(np.mean(pp >= thr))
    far = float(np.mean(pn >= thr))
    log(f"próg {thr:.3f}: wykrywa {recall:.1%}, fałszywe alarmy {far:.3%} okien")

    # 6. eksport
    os.makedirs(ASSETS, exist_ok=True)
    layers = []
    for k, (w, b) in enumerate(zip(clf.coefs_, clf.intercepts_)):
        last = k == len(clf.coefs_) - 1
        layers.append({"w": np.round(w, 6).tolist(), "b": np.round(b, 6).tolist(), "act": "none" if last else "relu"})
    sample = Xva[np.argmax(yva == 1)]
    model = {
        "name": "deskmate",
        "threshold": round(thr, 4),
        "min_frames": 2 if recall > 0.9 else 1,
        "mean": np.round(scaler.mean_, 6).tolist(),
        "scale": np.round(scaler.scale_, 6).tolist(),
        "layers": layers,
        "test": {
            "input": np.round(sample, 6).tolist(),
            "score": float(clf.predict_proba(scaler.transform(np.round(sample, 6)[None, :]))[0, 1]),
        },
        "info": {
            "trained": time.strftime("%Y-%m-%d"),
            "positives": int(len(Xp)), "negatives": int(len(Xn)),
            "recall": round(recall, 4), "false_alarm_rate": round(far, 5),
            "voices": names, "openwakeword": openwakeword.__version__ if hasattr(openwakeword, "__version__") else "",
        },
    }
    with open(os.path.join(ASSETS, "deskmate.json"), "w") as f:
        json.dump(model, f, separators=(",", ":"))

    res = os.path.join(os.path.dirname(openwakeword.__file__), "resources", "models")
    for name in ("melspectrogram.tflite", "embedding_model.tflite"):
        src = os.path.join(res, name)
        if not os.path.exists(src):
            src = download(OWW_RELEASE + name, os.path.join(CACHE, name))
        shutil.copy(src, os.path.join(ASSETS, name))

    with open(os.path.join(ROOT, "raport.md"), "w") as f:
        f.write(f"""# Raport treningu słowa budzącego

- Data: {time.strftime("%Y-%m-%d %H:%M")}
- Głosy: {", ".join(names)}
- Okna treningowe: {len(Xp)} pozytywnych, {len(Xn)} negatywnych (20% odłożone do sprawdzenia)
- Próg: **{thr:.3f}**, kolejnych ramek: {model["min_frames"]}
- Odłożone pozytywne wykryte: **{recall:.1%}**
- Odłożone negatywne z fałszywym alarmem: **{far:.3%}** okien (okno = 80 ms kroku; ~{far * 45000:.0f} na godzinę ciągłej mowy, przed wymogiem kolejnych ramek)
- Rozmiar: deskmate.json {os.path.getsize(os.path.join(ASSETS, "deskmate.json")) // 1024} KB

Model jest trenowany na syntetycznych głosach. Prawdziwy test to robot na biurku: jeśli budzi się sam
– podnieś `threshold` w `deskmate.json`; jeśli Cię nie słyszy – obniż go albo dodaj nagrania do `nagrania/`.
""")
    log("gotowe")


if __name__ == "__main__":
    main()
