"use strict";

const $ = (id) => document.getElementById(id);
const switches = ["noise", "echo", "auto"];

// The pairing token arrives in the link's #fragment, which is never sent in HTTP requests.
const fromLink = new URLSearchParams(location.hash.slice(1)).get("t");
if (fromLink) {
  store("token", fromLink);
  history.replaceState(null, "", location.pathname);
}
const token = fromLink || load("token");

let session = null; // everything belonging to one start..stop run
let level = 0;

function store(key, value) {
  try { localStorage.setItem("phonemic." + key, value); } catch { /* private mode */ }
}
function load(key) {
  try { return localStorage.getItem("phonemic." + key); } catch { return null; }
}

const COPY = {
  idle: ["Not connected", "Tap to start", "Your voice will play into your PC's virtual mic."],
  connecting: ["Connecting", "Connecting…", "Looking for your PC on this Wi-Fi."],
  live: ["Live", "You're live", "Tap the button to mute."],
  muted: ["Muted", "Muted", "Your PC hears nothing. Tap to unmute."],
};

function show(state, hint) {
  const [status, headline, text] = COPY[state];
  document.body.dataset.state = state;
  $("status").textContent = state === "live" && session?.pc ? "Live · " + session.pc : status;
  $("headline").textContent = headline;
  $("hint").textContent = hint || text;
  $("coverState").textContent = headline;
  $("mic").setAttribute("aria-label",
    { idle: "Start microphone", connecting: "Cancel", live: "Mute", muted: "Unmute" }[state]);
  $("stop").disabled = $("dim").disabled = state === "idle";
  if (state === "idle" || state === "connecting") $("ping").textContent = $("buffer").textContent = "–";
}

function micConstraints() {
  return {
    audio: {
      channelCount: 1,
      noiseSuppression: $("noise").checked,
      echoCancellation: $("echo").checked,
      autoGainControl: $("auto").checked,
    },
  };
}

async function start() {
  if (!token) return show("idle", "Scan the QR code shown on your PC to pair this phone.");
  if (!navigator.mediaDevices?.getUserMedia) {
    return show("idle", "This browser blocks the mic here. Open the https link from your PC in Chrome.");
  }
  const s = (session = { muted: false, retries: 0 });
  show("connecting");
  try {
    const context = new AudioContext({ sampleRate: 48000, latencyHint: "interactive" });
    s.context = context;
    await context.audioWorklet.addModule("static/worklet.js");
    const stream = await navigator.mediaDevices.getUserMedia(micConstraints());
    if (session !== s) { // cancelled while the permission prompt was open
      stream.getTracks().forEach((t) => t.stop());
      return;
    }
    s.boost = context.createGain();
    s.boost.gain.value = $("gain").value / 100;
    s.analyser = context.createAnalyser();
    s.analyser.fftSize = 512;
    s.sender = new AudioWorkletNode(context, "pcm-sender", { numberOfOutputs: 0 });
    s.boost.connect(s.analyser);
    s.boost.connect(s.sender);
    useStream(s, stream);
    s.sender.port.onmessage = ({ data }) => {
      const ws = s.socket;
      // Drop audio rather than let delay pile up when Wi-Fi stalls.
      if (!s.muted && s.ready && ws.readyState === WebSocket.OPEN && ws.bufferedAmount < 32000) ws.send(data);
    };
    await context.resume();
    s.startedAt = Date.now();
    connect(s);
    keepAwake();
  } catch (error) {
    if (session !== s) return;
    stop(error.name === "NotAllowedError"
      ? "Mic permission was blocked. Allow it in the browser's site settings."
      : "Could not start the mic: " + error.message);
  }
}

function useStream(s, stream) {
  s.source?.disconnect();
  s.stream?.getTracks().forEach((t) => t.stop());
  s.stream = stream;
  s.source = s.context.createMediaStreamSource(stream);
  s.source.connect(s.boost);
  // A phone call or another app can take the mic away.
  stream.getAudioTracks()[0].onended = () => {
    if (session === s && s.stream === stream) stop("The phone stopped the mic. Tap to start again.");
  };
}

function connect(s) {
  const ws = new WebSocket(`${location.protocol === "https:" ? "wss" : "ws"}://${location.host}/ws`);
  s.socket = ws;
  ws.onopen = () => ws.send(JSON.stringify({ token, rate: s.context.sampleRate }));
  ws.onmessage = ({ data }) => {
    const message = JSON.parse(data);
    if (message.type === "ready") {
      s.ready = true;
      s.retries = 0;
      s.pc = message.pc;
      show(s.muted ? "muted" : "live");
    } else if (message.type === "pong") {
      $("ping").textContent = Math.round(performance.now() - message.t) + " ms";
      $("buffer").textContent = message.buffer + " ms";
    }
  };
  ws.onclose = ({ code }) => {
    if (session !== s) return;
    s.ready = false;
    if (code === 4001) return stop("Pairing failed. Scan the QR code on your PC again.");
    if (code === 4002) return stop("Another device took over the mic.");
    if (code === 4003) return stop("Your PC could not open its audio device. Check the PC window.");
    show("connecting", ++s.retries > 3 ? "Still trying. Is PhoneMic running on your PC?" : "Reconnecting to your PC…");
    s.timer = setTimeout(() => connect(s), Math.min(500 * s.retries, 3000));
  };
}

function stop(reason) {
  const s = session;
  session = null;
  if (s) {
    clearTimeout(s.timer);
    s.socket?.close();
    s.stream?.getTracks().forEach((t) => t.stop());
    s.context?.close();
    s.wakeLock?.release().catch(() => {});
  }
  $("cover").hidden = true;
  $("time").textContent = "0:00";
  show("idle", typeof reason === "string" ? reason : undefined);
}

function toggleMute() {
  const s = session;
  s.muted = !s.muted;
  // Also disable the track, so nothing is captured into the stream while muted.
  s.stream?.getAudioTracks().forEach((t) => (t.enabled = !s.muted));
  if (s.ready) {
    if (s.muted) s.socket.send(JSON.stringify({ type: "mute" }));
    show(s.muted ? "muted" : "live");
  }
  navigator.vibrate?.(s.muted ? [30, 60, 30] : 30);
}

async function keepAwake() {
  const s = session;
  if (!s || !navigator.wakeLock || document.visibilityState !== "visible") return;
  try {
    const lock = await navigator.wakeLock.request("screen");
    if (session === s) s.wakeLock = lock;
    else lock.release();
  } catch { /* battery saver can refuse */ }
}

$("mic").onclick = () => {
  if (!session) start();
  else if (session.ready) toggleMute();
  else stop();
};
$("stop").onclick = () => stop();
$("dim").onclick = () => ($("cover").hidden = false);

let lastTap = 0;
$("cover").addEventListener("pointerup", () => {
  const now = Date.now();
  if (now - lastTap < 400) $("cover").hidden = true;
  lastTap = now;
});

document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "visible" && session) {
    session.context?.resume();
    keepAwake();
  }
});

for (const id of switches) {
  const saved = load(id);
  if (saved !== null) $(id).checked = saved === "1";
  $(id).onchange = async () => {
    store(id, $(id).checked ? "1" : "0");
    const s = session;
    if (!s?.stream) return;
    try {
      // Android only applies these reliably to a freshly opened mic.
      s.stream.getTracks().forEach((t) => t.stop());
      const stream = await navigator.mediaDevices.getUserMedia(micConstraints());
      if (session !== s) return stream.getTracks().forEach((t) => t.stop());
      useStream(s, stream);
      stream.getAudioTracks()[0].enabled = !s.muted;
    } catch {
      stop("Could not reopen the mic. Tap to start again.");
    }
  };
}

function applyGain() {
  $("gainValue").textContent = $("gain").value + "%";
  if (session?.boost) session.boost.gain.value = $("gain").value / 100;
}
$("gain").value = load("gain") ?? 100;
$("gain").oninput = () => { applyGain(); store("gain", $("gain").value); };
applyGain();

setInterval(() => {
  if (!session?.startedAt) return;
  const seconds = Math.floor((Date.now() - session.startedAt) / 1000);
  $("time").textContent = `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`;
  if (session.ready && session.socket.readyState === WebSocket.OPEN) {
    session.socket.send(JSON.stringify({ type: "ping", t: performance.now() }));
  }
}, 1000);

// Circular waveform around the button.
const canvas = $("ring");
const brush = canvas.getContext("2d");
const BARS = 72;
const heights = new Float32Array(BARS);
const wave = new Float32Array(512);

function draw() {
  const size = Math.round(canvas.clientWidth * devicePixelRatio);
  if (canvas.width !== size) canvas.width = canvas.height = size;
  brush.clearRect(0, 0, size, size);

  const active = session?.analyser && !session.muted;
  if (active) session.analyser.getFloatTimeDomainData(wave);

  let total = 0;
  const color = getComputedStyle(document.body).getPropertyValue("--tone");
  brush.strokeStyle = color;
  brush.lineCap = "round";
  brush.lineWidth = size * 0.012;

  for (let i = 0; i < BARS; i++) {
    let peak = 0;
    if (active) {
      const from = Math.floor((i * wave.length) / BARS);
      const to = Math.floor(((i + 1) * wave.length) / BARS);
      for (let j = from; j < to; j++) peak = Math.max(peak, Math.abs(wave[j]));
    }
    heights[i] = Math.max(Math.min(1, Math.sqrt(peak)), heights[i] * 0.86);
    total = Math.max(total, peak);

    const angle = (i / BARS) * Math.PI * 2 - Math.PI / 2;
    const inner = size * 0.335;
    const outer = inner + size * (0.012 + heights[i] * 0.13);
    brush.globalAlpha = 0.3 + heights[i] * 0.7;
    brush.beginPath();
    brush.moveTo(size / 2 + Math.cos(angle) * inner, size / 2 + Math.sin(angle) * inner);
    brush.lineTo(size / 2 + Math.cos(angle) * outer, size / 2 + Math.sin(angle) * outer);
    brush.stroke();
  }

  level = Math.max(Math.min(1, Math.sqrt(total)), level * 0.9);
  $("level").style.transform = `scaleX(${level < 0.02 ? 0 : level})`;
  requestAnimationFrame(draw);
}

show("idle", token ? undefined : "Scan the QR code shown on your PC to pair this phone.");
requestAnimationFrame(draw);
