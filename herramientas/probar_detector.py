"""Prueba el detector entrenado de «Morsis» con voces sintéticas (en GitHub Actions).
Calcula el puntaje de dos formas: con openWakeWord (la referencia) y con la misma cuenta que hace la app (Kotlin),
para saber si el problema es el modelo o la app."""
import sys, wave, urllib.request, os, numpy as np, onnxruntime as ort
A = 'android/app/src/main/assets/'
VOCES = {'es_AR-daniela-high': 'es/es_AR/daniela/high/', 'es_ES-davefx-medium': 'es/es_ES/davefx/medium/',
         'es_MX-ald-medium': 'es/es_MX/ald/medium/', 'en_US-lessac-medium': 'en/en_US/lessac/medium/'}
FRASES = ['Morsis', 'Morsis, qué hora es', 'Hola, buen día', 'Pasame la cinta', 'Mercedes']
from piper import PiperVoice
def sintetizar(voz, texto):
    m = f'/tmp/{voz}.onnx'
    if not os.path.exists(m):
        base = 'https://huggingface.co/rhasspy/piper-voices/resolve/main/' + VOCES[voz] + voz
        urllib.request.urlretrieve(base + '.onnx', m); urllib.request.urlretrieve(base + '.onnx.json', m + '.json')
    v = PiperVoice.load(m)
    with wave.open('/tmp/t.wav', 'wb') as w:
        try: v.synthesize_wav(texto, w)
        except AttributeError: v.synthesize(texto, w)
    with wave.open('/tmp/t.wav') as w:
        sr = w.getframerate(); x = np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16)
    if sr != 16000:
        import scipy.signal; x = scipy.signal.resample_poly(x.astype(np.float32), 16000, sr).clip(-32768, 32767).astype(np.int16)
    return np.concatenate([np.zeros(16000, np.int16), x, np.zeros(16000, np.int16)])

# Referencia: openWakeWord
from openwakeword.model import Model
def ref(x):
    m = Model(wakeword_models=[A + 'morsis.onnx'], inference_framework='onnx',
              melspec_model_path=A + 'melspectrogram.onnx', embedding_model_path=A + 'embedding_model.onnx')
    best = 0
    for i in range(0, len(x) - 1280, 1280):
        p = m.predict(x[i:i + 1280]); best = max(best, max(p.values()))
    return best

# Como la app (copia de DetectorEntrenado.kt)
mel = ort.InferenceSession(A + 'melspectrogram.onnx'); emb = ort.InferenceSession(A + 'embedding_model.onnx'); ww = ort.InferenceSession(A + 'morsis.onnx')
def app(x):
    crudo = np.zeros(1280 + 480, np.int16); melbuf = [np.ones(32, np.float32)] * 76; embbuf = []; n = 0; best = 0
    for i in range(0, len(x) - 1280, 1280):
        crudo = np.concatenate([crudo[1280:], x[i:i + 1280]])
        o = mel.run(None, {mel.get_inputs()[0].name: crudo.astype(np.float32)[None]})[0].reshape(-1, 32) / 10 + 2
        melbuf += list(o); melbuf = melbuf[-970:]
        v = np.array(melbuf[-76:], np.float32)[None, :, :, None]
        embbuf.append(emb.run(None, {emb.get_inputs()[0].name: v})[0].reshape(-1)[:96]); embbuf = embbuf[-16:]
        if len(embbuf) < 16: continue
        p = float(ww.run(None, {ww.get_inputs()[0].name: np.array(embbuf, np.float32)[None]})[0].reshape(-1)[0]); n += 1
        if n > 5: best = max(best, p)
    return best

print('entradas morsis.onnx:', [(i.name, i.shape) for i in ww.get_inputs()])
for voz in VOCES:
    for f in FRASES:
        x = sintetizar(voz, f)
        print(f'{voz:22s} {f!r:28s} referencia={ref(x):.2f}  app={app(x):.2f}')
