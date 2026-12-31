#!/usr/bin/env python3
"""Builds app/src/main/assets/www/asr/headless.html from asr/index.html.

The four verified worker scripts (threads-src, worker-src, helper-src, lid-src) are copied
VERBATIM from index.html, so headless.html speaks the exact same tinyasr worker protocol.
Only the small page-level driver below is new: it loads the engine + one model, fetches the
recording from the local asset server (/__pending_audio.wav), transcribes it with the worker's
"file" command and hands the text back through AndroidInlineBridge.onTranscript(token, text).
"""
import os
import re

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, "app/src/main/assets/www/asr/index.html")
DST = os.path.join(ROOT, "app/src/main/assets/www/asr/headless.html")

html = open(SRC, encoding="utf-8").read()

blocks = {}
for m in re.finditer(r'<script id="([a-z-]+)" type="text/plain">(.*?)</script>', html, re.S):
    blocks[m.group(1)] = m.group(2)

for name in ("threads-src", "worker-src", "helper-src", "lid-src"):
    if name not in blocks:
        raise SystemExit("missing script block: " + name)

DRIVER = r'''<script>
"use strict";
// ---------------------------------------------------------------------------
// v1.3 headless inline ASR page — driven by BubbleAccessibilityService inside a
// hidden 1x1 WebView. It reuses the exact tinyasr worker scripts of index.html
// (copied verbatim above) and talks to Kotlin through window.AndroidInlineBridge:
//   boot -> onAsrReady(threads)
//   model loaded -> onModelReady(file)
//   __inlineTranscribe(token, mode) -> onTranscript(token, text) | onError(token, message)
// The recording is never pushed through JavaScript: the local asset server keeps it
// in memory at /__pending_audio.wav and this page fetches it (16 kHz mono PCM-16 WAV).
// ---------------------------------------------------------------------------
const $id = function (id) { return document.getElementById(id); };
function dbg(s) { try { var el = $id("s"); if (el) el.textContent = String(s); } catch (e) {} }
function callBridge(name, a, b) {
  try {
    var br = window.AndroidInlineBridge;
    if (!br) return;
    if (name === "onTranscript") { if (br.onTranscript) br.onTranscript(a, b); }
    else if (name === "onError") { if (br.onError) br.onError(a, b); }
    else if (br[name]) { br[name](a); }
  } catch (e) {}
}

const BASE = "../models/";
// The two models bundled in the APK (same files the main page uses).
const MODELS = {
  fa: { file: "fa.tzf", lang: "fa" },
  en: { file: "en-ru-uk.tzf", lang: "en" }
};
async function fetchModelFile(name) {
  const r = await fetch(name + ".gz", { cache: "no-store" });
  if (r.ok) return r;
  const plain = await fetch(name, { cache: "no-store" });
  if (!plain.ok) throw new Error(name + ": " + plain.status);
  return plain;
}
async function gunzip(buf) {
  const b = new Uint8Array(buf, 0, Math.min(2, buf.byteLength));
  if (b[0] !== 0x1f || b[1] !== 0x8b) return buf;
  return new Response(new Blob([buf]).stream().pipeThrough(new DecompressionStream("gzip"))).arrayBuffer();
}
const get = f => fetch(f, { cache: "no-store" }).then(r => { if (!r.ok) throw new Error(f + ": " + r.status); return r.arrayBuffer(); });
const pick = name => get(name + "-relaxed.wasm").catch(() => null).then(b => b && WebAssembly.validate(b) ? b : get(name + ".wasm"));
const threads = self.crossOriginIsolated && typeof SharedArrayBuffer === "function" ? Math.min(4, navigator.hardwareConcurrency || 1) : 1;
function engineWorker(id) {
  const src = URL.createObjectURL(new Blob([$id("threads-src").textContent, $id(id).textContent], { type: "text/javascript" }));
  const w = new Worker(src);
  // WebKit still needs the blob after the Worker constructor returns.
  const release = () => URL.revokeObjectURL(src);
  w.addEventListener("message", release, { once: true });
  w.addEventListener("error", release, { once: true });
  return w;
}

// ---------------------------------------------------------------- recognition worker
let worker = null, bootP = null, workerReadyResolve = null;
const loadWaiters = {};
const loaded = {}, loading = {};
let busy = false, curToken = null, committed = [], partialW = [];

function wordsToText(ws) {
  let s = "";
  for (const w of ws) {
    if (!w) continue;
    if (w.text === "\n" || w.text === "\n\n") { s += w.text; continue; }
    s += (s && !/\s$/.test(s) && !w.join ? " " : "") + w.text;
  }
  return s.replace(/[ \t]+\n/g, "\n").replace(/\n{3,}/g, "\n\n").trim();
}

function finishText(tok, text) {
  curToken = null; busy = false; committed = []; partialW = [];
  callBridge("onTranscript", String(tok || ""), String(text == null ? "" : text));
}

function failCurrent(msg) {
  if (!curToken && !busy) return;
  const tok = curToken || "";
  curToken = null; busy = false; committed = []; partialW = [];
  dbg("failed: " + msg);
  callBridge("onError", String(tok), String(msg == null ? "failed" : msg));
}

function onWorker(ev) {
  const m = ev.data;
  if (!m || !m.type) return;
  if (m.type === "ready") {
    if (workerReadyResolve) { const r = workerReadyResolve; workerReadyResolve = null; r(); }
  } else if (m.type === "loaded") {
    const w = loadWaiters[m.file];
    if (w) { delete loadWaiters[m.file]; try { w.res(); } catch (e) {} }
  } else if (m.type === "error") {
    dbg("worker error: " + m.text);
    for (const k in loadWaiters) {
      const w = loadWaiters[k];
      delete loadWaiters[k];
      try { w.rej(new Error(String(m.text || "worker error"))); } catch (e) {}
    }
    failCurrent(String(m.text || "worker error"));
  } else if (m.type === "events") {
    const evs = m.ev || [];
    for (const e of evs) {
      if (!e) continue;
      if (e.type === "commit") { committed.push(...(e.words || [])); partialW = []; }
      else if (e.type === "replace") { committed = (e.words || []).slice(); partialW = []; }
      else if (e.type === "partial") { partialW = [].concat(e.open || [], e.tail || []); }
    }
  } else if (m.type === "filedone") {
    const tok = curToken || "";
    const text = wordsToText(committed.concat(partialW));
    finishText(tok, text);
    dbg("done: " + text);
  }
}

function boot() {
  if (bootP) return bootP;
  bootP = (async () => {
    dbg("loading engine…");
    const [wasm, vad, para, mt] = await Promise.all([
      pick("tinyasr"),
      fetchModelFile(BASE + "silero_vad.onnx").then(r => r.arrayBuffer()).then(gunzip),
      fetchModelFile(BASE + "tinypar.tpar").then(r => r.arrayBuffer()).then(gunzip).catch(() => null),
      threads > 1 ? pick("tinyasr-mt").catch(() => null) : null
    ]);
    worker = engineWorker("worker-src");
    worker.onmessage = onWorker;
    worker.onerror = () => { failCurrent("worker crashed"); };
    const readyP = new Promise(res => { workerReadyResolve = res; });
    worker.postMessage(
      { type: "init", wasm, vad, para, mt, threads, helper: $id("helper-src").textContent },
      [wasm, vad].concat(para ? [para] : []).concat(mt ? [mt] : [])
    );
    await readyP;
    dbg("engine ready (" + threads + " thread" + (threads > 1 ? "s" : "") + ")");
    callBridge("onAsrReady", String(threads));
  })().catch(e => { bootP = null; throw e; });
  return bootP;
}

function getModel(lang) {
  const M = MODELS[lang] || MODELS.fa;
  if (loaded[M.file]) return Promise.resolve();
  if (loading[M.file]) return loading[M.file];
  loading[M.file] = (async () => {
    try {
      dbg("loading model " + M.file + "…");
      const r = await fetchModelFile(BASE + M.file);
      const buf = await gunzip(await r.arrayBuffer());
      await new Promise((res, rej) => {
        loadWaiters[M.file] = { res, rej };
        worker.postMessage({ type: "model", file: M.file, buf }, [buf]);
      });
      loaded[M.file] = true;
      dbg("model ready " + M.file);
      callBridge("onModelReady", M.file);
    } catch (e) {
      delete loading[M.file];
      throw e;
    }
  })();
  return loading[M.file];
}

// ---------------------------------------------------------------- tinylid (only for mode "auto")
let lid = null, lidLangs = null, lidBootP = null, lidSeq = 0;
const lidWait = {};
function lidBoot() {
  if (lidBootP) return lidBootP;
  lidBootP = (async () => {
    const [wasm, model, mt] = await Promise.all([
      pick("tinyasr"),
      fetchModelFile(BASE + "tinylid.bin").then(r => r.arrayBuffer()).then(gunzip),
      threads > 1 ? pick("tinyasr-mt").catch(() => null) : null
    ]);
    lid = engineWorker("lid-src");
    const rdy = new Promise((res, rej) => {
      lid.onmessage = ev => {
        const m = ev.data;
        if (!m || !m.type) return;
        if (m.type === "ready") { lidLangs = m.langs; res(); }
        else if (m.type === "probs") { const w = lidWait[m.id]; delete lidWait[m.id]; if (w) w(m.probs); }
        else if (m.type === "error") rej(new Error(String(m.text || "lid error")));
      };
      lid.onerror = () => rej(new Error("lid worker crashed"));
    });
    lid.postMessage(
      { type: "init", wasm, model, mt, threads, helper: $id("helper-src").textContent },
      [wasm, model].concat(mt ? [mt] : [])
    );
    await rdy;
    dbg("tinylid ready");
  })().catch(e => { lidBootP = null; throw e; });
  return lidBootP;
}
function lidPredict(x) {
  const id = ++lidSeq;
  return new Promise(res => {
    lidWait[id] = probs => res(probs || null);
    lid.postMessage({ type: "predict", id, x }, [x.buffer]);
  });
}
async function detectLang(x) {
  try {
    await lidBoot();
    if (!lid || !lidLangs) return "fa";
    const n = Math.min(x.length, 30 * 16000);
    const clip = new Float32Array(x.subarray(0, n));   // copy: x is still needed for the transcription
    const probs = await lidPredict(clip);
    if (!probs) return "fa";
    let best = null;
    for (let i = 0; i < lidLangs.length; i++) {
      const l = lidLangs[i];
      if (l !== "en" && l !== "fa") continue;
      if (!best || probs[i] > best.p) best = { lang: l, p: probs[i] };
    }
    if (best) dbg("tinylid: " + best.lang + " " + Math.round(best.p * 100) + "%");
    if (best && best.p >= 0.55) return best.lang;
  } catch (e) {
    dbg("tinylid failed: " + e);
  }
  return "fa";
}

// ---------------------------------------------------------------- WAV → Float32 (16 kHz mono)
function parseWavPcm16(buf) {
  const dv = new DataView(buf);
  if (dv.byteLength < 44) throw new Error("wav too short");
  const tag = (o) => String.fromCharCode(dv.getUint8(o), dv.getUint8(o + 1), dv.getUint8(o + 2), dv.getUint8(o + 3));
  if (tag(0) !== "RIFF" || tag(8) !== "WAVE") throw new Error("not a wav");
  let off = 12, dataOff = -1, dataLen = 0, sampleRate = 16000, channels = 1;
  while (off + 8 <= dv.byteLength) {
    const id = tag(off);
    const len = dv.getUint32(off + 4, true);
    if (id === "fmt ") {
      channels = dv.getUint16(off + 10, true) || 1;
      sampleRate = dv.getUint32(off + 12, true) || 16000;
    } else if (id === "data") {
      dataOff = off + 8;
      dataLen = Math.min(len, dv.byteLength - dataOff);
      break;
    }
    off += 8 + len + (len % 2);
  }
  if (dataOff < 0) throw new Error("wav has no data chunk");
  const frames = Math.floor(dataLen / (2 * channels));
  const out = new Float32Array(frames);
  if (channels === 1) {
    for (let i = 0; i < frames; i++) out[i] = dv.getInt16(dataOff + i * 2, true) / 32768;
  } else {
    for (let i = 0; i < frames; i++) {
      let s = 0;
      for (let c = 0; c < channels; c++) s += dv.getInt16(dataOff + (i * channels + c) * 2, true);
      out[i] = s / (32768 * channels);
    }
  }
  return { samples: out, sampleRate };
}
function resample(x, fromRate, toRate) {
  const ratio = fromRate / toRate;
  const n = Math.floor(x.length / ratio);
  const out = new Float32Array(n);
  for (let i = 0; i < n; i++) {
    const p = i * ratio, k = Math.floor(p), f = p - k;
    const a = x[k], b = k + 1 < x.length ? x[k + 1] : a;
    out[i] = a + (b - a) * f;
  }
  return out;
}

// ---------------------------------------------------------------- native entry point
window.__inlineTranscribe = async function (token, mode) {
  const tok = String(token == null ? "" : token);
  if (busy) { callBridge("onError", tok, "busy"); return; }
  busy = true; curToken = tok; committed = []; partialW = [];
  try {
    await boot();
    dbg("fetching recording…");
    const resp = await fetch("../__pending_audio.wav?t=" + encodeURIComponent(tok), { cache: "no-store" });
    if (!resp.ok) throw new Error("audio " + resp.status);
    const wav = parseWavPcm16(await resp.arrayBuffer());
    let x = wav.samples;
    if (wav.sampleRate !== 16000) x = resample(x, wav.sampleRate, 16000);
    if (x.length < 2400) { finishText(tok, ""); return; }     // < 0.15 s: nothing to hear
    let lang = "fa";
    if (mode === "en") lang = "en";
    else if (mode === "auto") lang = await detectLang(x);
    else lang = "fa";
    const M = MODELS[lang] || MODELS.fa;
    dbg("loading model for " + lang + "…");
    await getModel(lang);
    dbg("transcribing " + (x.length / 16000).toFixed(1) + "s (" + lang + ")…");
    worker.postMessage({ type: "file", file: M.file, x: x, lang: M.lang }, [x.buffer]);
  } catch (e) {
    dbg("failed: " + e);
    failCurrent(String((e && e.message) || e));
  }
};

// ---------------------------------------------------------------- start-up / pre-warm
(async () => {
  try {
    let m = "fa";
    try {
      const q = new URLSearchParams(location.search).get("mode");
      if (q === "fa" || q === "en" || q === "auto") m = q;
    } catch (e) {}
    await boot();
    await getModel(m === "en" ? "en" : "fa");
    if (m === "auto") { try { lidBoot(); } catch (e) {} }
  } catch (e) {
    dbg("boot failed: " + e);
    callBridge("onError", "", String((e && e.message) || e));
  }
})();
</script>'''

parts = []
parts.append('<!doctype html>\n<html lang="fa">\n<head>\n<meta charset="utf-8">\n'
             '<meta name="viewport" content="width=device-width, initial-scale=1">\n'
             '<title>inline-asr</title>\n'
             '<style>html,body{margin:0;background:#101825;color:#94A3B8;font:11px monospace}'
             '#s{position:fixed;left:4px;top:4px;right:4px;white-space:pre-wrap}</style>\n'
             '</head>\n<body>\n<div id="s">inline-asr</div>\n')
for name in ("threads-src", "worker-src", "helper-src", "lid-src"):
    parts.append('<script id="%s" type="text/plain">%s</script>\n' % (name, blocks[name]))
parts.append(DRIVER + "\n</body>\n</html>\n")

out = "".join(parts)
open(DST, "w", encoding="utf-8").write(out)
print("wrote", DST, len(out), "bytes")
