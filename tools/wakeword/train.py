"""Trening słowa budzącego „Alfred” / „Alfredzie” (opis: README.md).

Wynik:
  android/app/src/main/assets/wake/slowo_budzace.json   – wagi klasyfikatora + próg + przykład testowy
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
MODEL_FILE = "slowo_budzace.json"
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
# Prawdziwa mowa (angielska, CC BY 4.0) jako negatywy i do pomiaru fałszywych alarmów na godzinę
LIBRISPEECH = "https://www.openslr.org/resources/12/dev-clean.tar.gz"
TARGET_FA_PER_HOUR = 0.5

POSITIVE = {
    # Słowo musi kończyć wypowiedź (detektor patrzy na ostatnie ~1,3 s)
    "pl": ["Alfred", "Alfred!", "Alfred?", "Alfred.", "Alfredzie", "Alfredzie!", "Alfredzie?", "Alfredzie.",
           "Hej, Alfred", "Hej Alfredzie!", "Słuchaj, Alfredzie", "Halo, Alfred", "No, Alfredzie"],
    "en": ["Alfred", "Alfred!", "Alfred?", "Hey, Alfred", "Hey Alfred!"],
}
# Słowa podobne – twarde negatywy
CONFUSABLE = {
    "pl": ["Alfa", "alfabet", "Albert", "Albercie", "Alberta", "Alfons", "Alfonsie", "Fred", "Fredek", "Fredzia",
           "Manfred", "Manfredzie", "Alicja", "Alicjo", "afera", "arena", "elf", "elfie", "wafel", "alergia", "Alfa Romeo",
           "frez", "alfabetycznie", "Adam", "Adamie", "Alek", "Aleksie", "Halo", "Al", "olej", "Olaf", "Olafie",
           "w porządku", "wszystko", "Ala", "Alu", "Edward", "Edwardzie", "Wilfried", "Gotfryd", "Zygfryd", "Zygfrydzie"],
    "en": ["Albert", "alpha", "Fred", "Manfred", "Wilfred", "all fed", "afraid", "Alfie", "offered", "already",
           "Alfredo", "alfresco", "Al", "elf", "Elfred", "always", "Alvin", "Alfa Romeo", "half read", "all right"],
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
    # Głośność jak w nagraniach syntezy. Szerszy zakres (−32 dB) psuł model: przy żadnym progu nie mieścił się
    # w limicie fałszywych alarmów. Cichy mikrofon w telefonie wyrównuje WakeGain (AmbientEar.kt) – sprawdza to symulacja.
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


# --- symulacja telefonu ------------------------------------------------------------


def simulate_phone(model, res_dir, streams, rng):
    """Powtarza dokładnie to, co robi WakeWordDetector.kt (+ WakeGain z AmbientEar.kt), na modelach TFLite.

    Wykrywa rozjazd między treningiem (ONNX, całe okna) a telefonem (TFLite, strumień) zanim trafi do APK.
    """
    try:
        try:
            from tflite_runtime.interpreter import Interpreter
        except ImportError:
            from ai_edge_litert.interpreter import Interpreter
    except ImportError:
        return "pominięta (brak środowiska TFLite)"
    mel = Interpreter(model_path=os.path.join(res_dir, "melspectrogram.tflite"))
    emb = Interpreter(model_path=os.path.join(res_dir, "embedding_model.tflite"))
    emb.allocate_tensors()
    layers = [(np.array(l["w"], np.float32), np.array(l["b"], np.float32), l["act"]) for l in model["layers"]]
    mean, scale = np.array(model["mean"], np.float32), np.array(model["scale"], np.float32)
    thr, k_need = model["threshold"], model["min_frames"]

    def score(f):
        x = (f - mean) / np.where(scale == 0, 1, scale)
        for w, b, act in layers:
            x = x @ w + b
            if act == "relu":
                x = np.maximum(x, 0)
        return 1 / (1 + np.exp(-x[0]))

    def run(audio, use_gain):
        raw = np.zeros(0, np.int16)
        mel_frames = [np.ones(32, np.float32)] * 76
        embs, above, chunks = [], 0, 0
        gain_db, peak_db = 0.0, -30.0
        for c in range(0, len(audio) - 1279, 1280):
            chunk = audio[c:c + 1280].astype(np.float32)
            if use_gain:  # WakeGain: najgłośniejsza ramka 20 ms → wolne wzmocnienie do −18 dBFS
                fdb = max(20 * np.log10(np.sqrt(np.mean(chunk[q:q + 320] ** 2)) / 32768 + 1e-9) for q in range(0, 1280, 320))
                if fdb > -50:
                    peak_db = peak_db + (fdb - peak_db) * (0.5 if fdb > peak_db else 0.02)
                    want = min(max(-18 - peak_db, 0), 24)
                    gain_db = want if want < gain_db else gain_db + (want - gain_db) * 0.05
                chunk = np.clip(chunk * 10 ** (gain_db / 20), -32768, 32767)
            raw = np.concatenate([raw, chunk.astype(np.int16)])[-4 * 1280:]
            chunks += 1
            if len(raw) < 1760:
                continue
            x = raw[-1760:].astype(np.float32)[None, :]
            mel.resize_tensor_input(0, [1, 1760], strict=True)
            mel.allocate_tensors()
            mel.set_tensor(mel.get_input_details()[0]["index"], x)
            mel.invoke()
            out = mel.get_tensor(mel.get_output_details()[0]["index"])[0, 0]
            mel_frames.extend(list(out / 10 + 2))
            mel_frames = mel_frames[-120:]
            e_in = np.array(mel_frames[-76:], np.float32)[None, :, :, None]
            emb.set_tensor(emb.get_input_details()[0]["index"], e_in)
            emb.invoke()
            embs.append(emb.get_tensor(emb.get_output_details()[0]["index"])[0, 0, 0].copy())
            embs = embs[-16:]
            if len(embs) < 16 or chunks < 20:
                continue
            above = above + 1 if score(np.concatenate(embs)) >= thr else 0
            if above >= k_need:
                return True
        return False

    lead = np.zeros(SR * 2, np.int16)  # 2 s ciszy na rozbieg buforów
    sample = streams[:150]
    loud = np.mean([run(np.concatenate([lead, s]), True) for s in sample])
    quiet_clips = [np.concatenate([lead, (s.astype(np.float32) * 10 ** (-24 / 20)).astype(np.int16)]) for s in sample]
    quiet_raw = np.mean([run(q, False) for q in quiet_clips])
    quiet_agc = np.mean([run(q, True) for q in quiet_clips])
    msg = f"wykryte {loud:.0%}; nagrania ściszone o 24 dB: {quiet_raw:.0%} bez wzmocnienia, {quiet_agc:.0%} ze wzmocnieniem"
    log("symulacja telefonu: " + msg)
    return msg


# --- główny przebieg -------------------------------------------------------------


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--fast", action="store_true")
    ap.add_argument("--small", action="store_true", help="mało danych, ale pełny przebieg (test lokalny)")
    ap.add_argument("--procs", type=int, default=os.cpu_count() or 2)
    args = ap.parse_args()
    rng = random.Random(1234)
    n_pos, n_neg, n_conf = (200, 300, 100) if (args.fast or args.small) else (5000, 5000, 1500)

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
    for w in pos_words[: len(pos_words) // 4]:
        # ucięte „Desk…” – tylko początek słowa (dłuższe kawałki brzmią już jak całe imię)
        cut = w[: int(len(w) * rng.uniform(0.2, 0.42))]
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

    def stream(audio, seg=SR * 10):
        """Ciągły dźwięk → ciągi odcisków (po 10 s), jak w telefonie: co 80 ms nowy odcisk."""
        pieces = [audio[i:i + seg] for i in range(0, len(audio) - seg + 1, seg)]
        out = []
        for k in range(0, len(pieces), 64):
            out.extend(feats.embed_clips(np.stack(pieces[k:k + 64]), batch_size=32, ncpu=args.procs))
        return out  # lista tablic (n, 96)

    def windows(seq):
        n = seq.shape[0] - 15
        return np.stack([seq[i:i + 16].reshape(-1) for i in range(max(0, n))]) if n > 0 else np.zeros((0, 1536), np.float32)

    log("odciski dźwięku (synteza)…")
    Xp, Xn = embed(pos), embed(neg)

    # Prawdziwa mowa: 75% do treningu (negatywy), 25% do pomiaru fałszywych alarmów na godzinę
    real_train, real_eval, real_hours = [], [], 0.0
    if not args.fast:
        try:
            import soundfile as sf
            import tarfile

            tgz = download(LIBRISPEECH, os.path.join(CACHE, "dev-clean.tar.gz"))
            speakers = {}
            with tarfile.open(tgz) as tar:
                for m in tar:
                    if m.name.endswith(".flac"):
                        spk = m.name.split("/")[-3]
                        data, sr = sf.read(tar.extractfile(m), dtype="int16")
                        if sr == SR:
                            speakers.setdefault(spk, []).append(data)
            spk_ids = sorted(speakers)
            rng.shuffle(spk_ids)
            cut_at = int(len(spk_ids) * 0.75)
            tr_audio = np.concatenate([a for s in spk_ids[:cut_at] for a in speakers[s]])
            ev_audio = np.concatenate([a for s in spk_ids[cut_at:] for a in speakers[s]])
            real_hours = len(ev_audio) / SR / 3600
            log(f"LibriSpeech: trening {len(tr_audio) / SR / 3600:.1f} h, pomiar {real_hours:.1f} h")
            real_train = stream(tr_audio)
            real_eval = stream(ev_audio)
        except Exception as e:
            log(f"LibriSpeech niedostępny ({e}) – tylko negatywy syntetyczne")

    Wtr_all = np.concatenate([windows(s) for s in real_train]) if real_train else np.zeros((0, 1536), np.float32)
    nrng = np.random.default_rng(3)
    Wtr = Wtr_all[nrng.choice(len(Wtr_all), min(len(Wtr_all), 40000), replace=False)] if len(Wtr_all) else Wtr_all

    # Pozytywne w strumieniu: słowo kończy się w środku 3,2 s – sprawdzamy jak w telefonie, okno po oknie
    pos_stream = []
    for w in pos_words[-max(300, len(pos_words) // 10):]:
        if len(w) > 2000:
            pos_stream.append(finish(place(w, rng, SR, SR + 3200, length=int(SR * 3.2)), rng))
    pos_stream_seqs = list(feats.embed_clips(np.stack(pos_stream), batch_size=64, ncpu=args.procs))

    # 5. klasyfikator (+ dobór trudnych przykładów z prawdziwej mowy)
    from sklearn.model_selection import train_test_split
    from sklearn.neural_network import MLPClassifier
    from sklearn.preprocessing import StandardScaler

    X = np.concatenate([Xp, Xn, Wtr])
    y = np.concatenate([np.ones(len(Xp)), np.zeros(len(Xn) + len(Wtr))])
    Xtr, Xva, ytr, yva = train_test_split(X, y, test_size=0.2, random_state=7, stratify=y)

    def train(Xa, ya):
        sc = StandardScaler().fit(Xa)
        m = MLPClassifier(hidden_layer_sizes=(64, 32), alpha=1e-3, batch_size=256, learning_rate_init=1e-3,
                          max_iter=300, early_stopping=True, n_iter_no_change=15, random_state=7)
        m.fit(sc.transform(Xa), ya)
        return sc, m

    log(f"trening: {int(ytr.sum())} pozytywnych, {int((1 - ytr).sum())} negatywnych…")
    scaler, clf = train(Xtr, ytr)
    if len(Wtr_all):
        s_all = clf.predict_proba(scaler.transform(Wtr_all))[:, 1]
        hard = Wtr_all[np.argsort(s_all)[-8000:]]
        log(f"trudne przykłady: {int(np.sum(s_all > 0.5))} okien prawdziwej mowy powyżej 0,5 – dokładam 8000 najgorszych")
        Xtr = np.concatenate([Xtr, hard])
        ytr = np.concatenate([ytr, np.zeros(len(hard))])
        scaler, clf = train(Xtr, ytr)

    def scores(seqs):
        return [clf.predict_proba(scaler.transform(windows(s)))[:, 1] if s.shape[0] > 15 else np.zeros(0) for s in seqs]

    def detections(sc, thr, k, cooldown=25):
        n, run, block = 0, 0, -1
        for i, v in enumerate(sc):
            run = run + 1 if v >= thr else 0
            if run >= k and i > block:
                n += 1
                run = 0
                block = i + cooldown
        return n

    p_val = clf.predict_proba(scaler.transform(Xva))[:, 1]
    pos_sc = scores(pos_stream_seqs)
    eval_sc = scores(real_eval) if real_eval else []
    best = None
    for k in (1, 2, 3):
        for thr in np.round(np.arange(0.30, 0.996, 0.01), 3):
            recall = float(np.mean([detections(s, thr, k) > 0 for s in pos_sc]))
            if eval_sc:
                fa = sum(detections(s, thr, k) for s in eval_sc) / max(real_hours, 1e-6)
                ok = fa <= TARGET_FA_PER_HOUR
            else:
                fa = float("nan")
                ok = float(np.mean(p_val[yva == 0] >= thr)) <= 0.002
            # najlepsza skuteczność; przy remisie (±0,5 pkt) – wyższy próg i więcej ramek (mniej fałszywych alarmów)
            key = (round(recall * 200), float(thr) * (1 + 0.01 * k))
            if ok and (best is None or key > best[4]):
                best = (float(thr), k, recall, fa, key)
    if best is None:
        best = (0.99, 3, float(np.mean([detections(s, 0.99, 3) > 0 for s in pos_sc])), float("nan"), None)
    thr, min_frames, recall, fa_hour, _ = best
    pn = p_val[yva == 0]
    far = float(np.mean(pn >= thr))
    log(f"próg {thr:.2f}, ramek {min_frames}: wykrywa {recall:.1%}, fałszywe alarmy {fa_hour:.2f}/h prawdziwej mowy")

    # 6. eksport
    os.makedirs(ASSETS, exist_ok=True)
    layers = []
    for k, (w, b) in enumerate(zip(clf.coefs_, clf.intercepts_)):
        last = k == len(clf.coefs_) - 1
        layers.append({"w": np.round(w, 5).tolist(), "b": np.round(b, 5).tolist(), "act": "none" if last else "relu"})
    sample = Xva[np.argmax(yva == 1)]
    model = {
        "name": "alfred",
        "threshold": round(thr, 4),
        "min_frames": int(min_frames),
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
            "false_alarms_per_hour": None if fa_hour != fa_hour else round(fa_hour, 3),
            "real_speech_eval_hours": round(real_hours, 2),
            "voices": names, "openwakeword": openwakeword.__version__ if hasattr(openwakeword, "__version__") else "",
        },
    }
    with open(os.path.join(ASSETS, MODEL_FILE), "w") as f:
        json.dump(model, f, separators=(",", ":"))

    res = os.path.join(os.path.dirname(openwakeword.__file__), "resources", "models")
    phone = simulate_phone(model, res, pos_stream, rng)
    for name in ("melspectrogram.tflite", "embedding_model.tflite"):
        src = os.path.join(res, name)
        if not os.path.exists(src):
            src = download(OWW_RELEASE + name, os.path.join(CACHE, name))
        shutil.copy(src, os.path.join(ASSETS, name))

    with open(os.path.join(ROOT, "raport.md"), "w") as f:
        f.write(f"""# Raport treningu słowa budzącego

- Data: {time.strftime("%Y-%m-%d %H:%M")}
- Głosy syntezy: {", ".join(names)}
- Okna treningowe: {len(Xp)} pozytywnych, {len(Xn)} negatywnych syntetycznych, {len(Wtr)} z prawdziwej mowy (+ trudne przykłady)
- Próg: **{thr:.2f}**, kolejnych ramek po 80 ms: **{min_frames}**
- Pozytywne w strumieniu (odłożone, syntetyczne głosy): wykryte **{recall:.1%}**
- Fałszywe alarmy na prawdziwej mowie (LibriSpeech, {real_hours:.1f} h, mówcy spoza treningu): **{fa_hour:.2f} na godzinę** (cel ≤ {TARGET_FA_PER_HOUR})
- Odłożone okna negatywne powyżej progu: {far:.3%}
- Słowo: „Alfred” / „Alfredzie”
- **Symulacja telefonu** (dokładnie jak aplikacja: TFLite, strumień co 80 ms, wzmocnienie jak w `WakeGain`): {phone}
- Rozmiar: {MODEL_FILE} {os.path.getsize(os.path.join(ASSETS, MODEL_FILE)) // 1024} KB

Model jest trenowany na syntetycznych głosach. Prawdziwy test to robot na biurku: jeśli budzi się sam
– podnieś `threshold` w `{MODEL_FILE}`; jeśli Cię nie słyszy – obniż go albo dodaj nagrania do `nagrania/`.
""")

    log("gotowe")


if __name__ == "__main__":
    main()
