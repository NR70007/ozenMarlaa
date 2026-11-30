#!/usr/bin/env python3
"""Sends the same Mongolian audio clip to every Gemini model the key may use
and writes each model's transcript and answer times side by side.

The clip is cut into short pieces, as the Ozen app sends speech, and each
piece goes to each model with the instructions the app gives a general
model (or, for gemini-3.5-transcribe, the app's own transcription request).
Reads model-test/config.json; writes model-test/results/.
"""
import base64
import glob
import html
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request

API = "https://generativelanguage.googleapis.com/v1beta"
TRANSCRIBE = "gemini-3.5-transcribe"
NOT_FOR_SPEECH = ["embed", "image", "imagen", "tts", "live", "native-audio", "robotics", "computer-use", "veo", "aqa"]
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "results")
WORK = "/tmp/model-test"

PROMPT = (
    "You are writing live captions for a hard of hearing person. "
    "Transcribe the speech in this audio exactly as spoken, "
    "in Mongolian (in Mongolian Cyrillic letters). Do not translate, summarise, correct or add anything. "
    "When more than one person speaks, start a new line at every change of speaker and begin each line with a label "
    'such as "A:" or "B:". If people talk over each other, give each person their own line. '
    "If there is no clear speech, reply with nothing at all."
)


def call(url, key, body=None, timeout=120):
    data = json.dumps(body).encode() if body is not None else None
    request = urllib.request.Request(
        url, data=data, method="POST" if data else "GET",
        headers={"x-goog-api-key": key, "Content-Type": "application/json"},
    )
    started = time.time()
    try:
        with urllib.request.urlopen(request, timeout=timeout) as reply:
            return reply.status, json.loads(reply.read()), time.time() - started
    except urllib.error.HTTPError as error:
        return error.code, error.read().decode("utf-8", "replace")[:400], time.time() - started
    except Exception as error:  # timeouts, resets
        return 0, str(error)[:400], time.time() - started


def call_with_retries(url, key, body):
    for attempt in range(6):
        status, reply, seconds = call(url, key, body)
        if status not in (429, 500, 503, 0):
            return status, reply, seconds
        time.sleep(min(60, 8 * (attempt + 1)))
    return status, reply, seconds


def download(url, path):
    match = re.search(r"/d/([A-Za-z0-9_-]{10,})", url) or re.search(r"[?&]id=([A-Za-z0-9_-]{10,})", url)
    if "drive.google.com" in url and match:
        url = f"https://drive.usercontent.google.com/download?id={match.group(1)}&export=download&confirm=t"
    subprocess.run(["curl", "-sSL", "--fail", "-o", path, url], check=True)
    probe = subprocess.run(["ffprobe", "-v", "error", "-show_entries", "format=duration", "-of", "csv=p=0", path], capture_output=True, text=True)
    if probe.returncode != 0 or not probe.stdout.strip():
        sys.exit("The download is not an audio file. Is the Drive link shared as 'Anyone with the link'?")
    return float(probe.stdout.strip())


def models(key):
    status, reply, _ = call(f"{API}/models?pageSize=1000", key)
    if status != 200:
        sys.exit(f"Google refused the key's model list ({status}): {reply}")
    found = []
    for model in reply.get("models", []):
        code = model.get("name", "").removeprefix("models/")
        if not code.startswith("gemini-") or code == TRANSCRIBE or any(word in code for word in NOT_FOR_SPEECH):
            continue
        if "generateContent" not in model.get("supportedGenerationMethods", []):
            continue
        found.append((code, model.get("displayName") or code))
    return [(TRANSCRIBE, "Gemini Transcribe")] + sorted(set(found), reverse=True)


def transcribe(model, key, wav):
    data = base64.b64encode(wav).decode()
    if model == TRANSCRIBE:
        body = {
            "model": model,
            "input": [{"type": "audio", "mime_type": "audio/wav", "data": data}],
            "generation_config": {"transcription_config": {"language_codes": ["mn-MN"]}},
        }
        status, reply, seconds = call_with_retries(f"{API}/interactions", key, body)
        if status != 200:
            return None, f"error {status}: {reply}", seconds
        text = ""
        for step in reply.get("steps") or []:
            if step.get("type") not in (None, "model_output"):
                continue
            for part in step.get("content") or []:
                if part.get("type") in (None, "text"):
                    text += part.get("text") or ""
        return text.strip(), None, seconds
    body = {
        "contents": [{"role": "user", "parts": [{"text": PROMPT}, {"inline_data": {"mime_type": "audio/wav", "data": data}}]}],
        "generationConfig": {"temperature": 0},
    }
    status, reply, seconds = call_with_retries(f"{API}/models/{model}:generateContent", key, body)
    if status != 200:
        return None, f"error {status}: {reply}", seconds
    candidates = reply.get("candidates") or [{}]
    parts = (candidates[0].get("content") or {}).get("parts") or []
    return "".join(p.get("text", "") for p in parts if not p.get("thought")).strip(), None, seconds


def page(config, names, pieces, results):
    def cell(result):
        if result["error"]:
            return f'<td class="err">{html.escape(result["error"][:200])}</td>'
        return f'<td>{html.escape(result["text"]).replace(chr(10), "<br>")}<div class="t">{result["seconds"]:.1f} s</div></td>'

    head = "".join(f"<th>{html.escape(name)}<div class='t'>{html.escape(code)}</div></th>" for code, name in names)
    summary = ""
    for code, _ in names:
        done = [r for r in results[code] if not r["error"]]
        mean = sum(r["seconds"] for r in done) / len(done) if done else 0
        words = sum(len(r["text"].split()) for r in done)
        summary += f"<td><b>{mean:.1f} s</b> per piece<br>{words} words<br>{len(results[code]) - len(done)} failed</td>"
    rows = "".join(
        f"<tr><th class='time'>{piece['start']:.0f}–{piece['end']:.0f} s</th>" + "".join(cell(results[code][i]) for code, _ in names) + "</tr>"
        for i, piece in enumerate(pieces)
    )
    return f"""<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Gemini models on Mongolian</title><style>
body{{font:15px/1.45 system-ui,sans-serif;margin:16px;background:#fff;color:#111}}
table{{border-collapse:collapse}}td,th{{border:1px solid #ccc;padding:6px 8px;vertical-align:top;min-width:220px;text-align:left}}
th.time{{min-width:80px;white-space:nowrap}}.t{{color:#666;font-size:12px;font-weight:normal}}.err{{color:#a00;font-size:12px}}
.wrap{{overflow-x:auto}}</style></head><body>
<h1>Gemini models on Mongolian</h1>
<p>{config['seconds']} seconds from {config['start_seconds']} s into the recording, in {len(pieces)} pieces of {config['piece_seconds']} s, each sent to every model.</p>
<div class="wrap"><table><tr><th></th>{head}</tr><tr><th>Summary</th>{summary}</tr>{rows}</table></div></body></html>"""


def main():
    config = json.load(open(os.path.join(HERE, "config.json")))
    config.setdefault("start_seconds", 600)
    config.setdefault("seconds", 300)
    config.setdefault("piece_seconds", 15)
    if not config.get("audio_url"):
        print("No audio_url in config.json yet; nothing to test.")
        return
    key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not key:
        sys.exit("The repository has no GEMINI_API_KEY secret.")
    os.makedirs(WORK, exist_ok=True)
    os.makedirs(OUT, exist_ok=True)
    source = os.path.join(WORK, "audio")
    duration = download(config["audio_url"], source)
    start = min(config["start_seconds"], max(0, duration - config["seconds"]))
    clip = os.path.join(WORK, "clip.wav")
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-ss", str(start), "-t", str(config["seconds"]), "-i", source, "-ac", "1", "-ar", "16000", clip], check=True)
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", clip, "-f", "segment", "-segment_time", str(config["piece_seconds"]), "-c", "copy", os.path.join(WORK, "piece_%03d.wav")], check=True)
    files = sorted(glob.glob(os.path.join(WORK, "piece_*.wav")))
    pieces = [{"start": start + i * config["piece_seconds"], "end": start + (i + 1) * config["piece_seconds"]} for i in range(len(files))]
    listed = models(key)
    if config.get("models"):
        known = dict(listed)
        names = [(code, known.get(code, code)) for code in config["models"]]
    else:
        names = listed[: config.get("max_models", 10)]
    print("Models:", ", ".join(code for code, _ in names))
    results = {}
    for code, _ in names:
        results[code] = []
        for path in files:
            text, error, seconds = transcribe(code, key, open(path, "rb").read())
            results[code].append({"text": text or "", "error": error, "seconds": seconds})
            print(f"{code} {os.path.basename(path)} {seconds:.1f}s {'ERROR ' + error[:120] if error else (text or '')[:80]}")
        with open(os.path.join(OUT, f"{code}.txt"), "w", encoding="utf-8") as out:
            out.write("\n".join(r["text"] if not r["error"] else f"[{r['error']}]" for r in results[code]) + "\n")
    config["start_seconds"] = start
    with open(os.path.join(OUT, "results.json"), "w", encoding="utf-8") as out:
        json.dump({"config": config, "models": names, "pieces": pieces, "results": results}, out, ensure_ascii=False, indent=1)
    with open(os.path.join(OUT, "index.html"), "w", encoding="utf-8") as out:
        out.write(page(config, names, pieces, results))


if __name__ == "__main__":
    main()
