"use strict";

// Draws what the Rust side reports. It polls often enough for the waveform to follow the voice.
const $ = (id) => document.getElementById(id);
let state = { view: "starting", phone: "none", level: 0 };
let showingCode = false;
let drawnLink = "";

function render(next) {
  state = next;
  if (next.phone === "none") showingCode = false;
  const connected = next.phone !== "none" && !showingCode && next.view !== "error";
  document.body.dataset.view = connected ? "connected" : next.view;
  document.body.dataset.phone = next.phone;

  if (next.view === "error") {
    $("pairTitle").textContent = "Not running";
    $("pairHint").textContent = next.error;
    $("address").textContent = "";
  } else if (next.view === "pair") {
    $("pairTitle").textContent = "Scan to connect";
    $("pairHint").textContent = next.phone === "none" ? "Open PhoneMic on your phone" : "Add another phone with this code";
    $("address").textContent = next.address;
    $("copy").disabled = false;
    if (next.link !== drawnLink) drawCode(next.qr, (drawnLink = next.link));
  }
  $("showCode").textContent = "Show pairing code";
  $("liveTitle").textContent = next.phone === "muted" ? "Phone is muted" : "Phone is live";
  $("liveHint").textContent = next.phone === "muted" ? "Your apps hear nothing." : "Choose CABLE Output as the mic in your apps.";
  $("liveAddress").textContent = next.address || "";
  $("back").hidden = !showingCode;
}

function drawCode(rows) {
  const canvas = $("qr");
  const ratio = window.devicePixelRatio || 1;
  const cell = Math.max(1, Math.floor((236 * ratio) / rows.length)); // whole device pixels stay crisp
  canvas.width = canvas.height = cell * rows.length;
  canvas.style.width = canvas.style.height = canvas.width / ratio + "px";
  const brush = canvas.getContext("2d");
  brush.fillStyle = "#0e0e12";
  rows.forEach((row, y) => {
    for (let x = 0; x < row.length; x++) if (row[x] === "1") brush.fillRect(x * cell, y * cell, cell, cell);
  });
}

// "Show pairing code" flips to the QR while a phone is connected; this flips back.
const back = document.createElement("button");
back.type = "button";
back.id = "back";
back.className = "glass";
back.textContent = "Back to live view";
back.hidden = true;
$("pair").append(back);
back.onclick = () => { showingCode = false; render(state); };
$("showCode").onclick = () => { showingCode = true; render(state); };

$("copy").onclick = () => {
  const box = document.createElement("textarea");
  box.value = drawnLink;
  document.body.append(box);
  box.select();
  const copied = document.execCommand("copy");
  box.remove();
  $("copy").textContent = copied ? "Copied. Keep it private." : "Could not copy";
  setTimeout(() => ($("copy").textContent = "Copy pairing link"), 2500);
};
document.addEventListener("contextmenu", (event) => event.preventDefault());

// Ring of bars around the disc: each new level ripples out from the top.
const ring = $("ring");
const brush = ring.getContext("2d");
const BARS = 72;
const history = new Float32Array(BARS / 2 + 1);
const heights = new Float32Array(BARS);
let lastShift = 0;
let swell = 0;
let lastVoice = "0";

function draw(time) {
  requestAnimationFrame(draw);
  const level = state.phone === "live" ? state.level : 0;
  if (time - lastShift > 30) {
    history.copyWithin(1, 0);
    history[0] = level;
    lastShift = time;
  }
  swell += (level - swell) * 0.2;
  const voice = swell < 0.005 ? "0" : swell.toFixed(2);
  if (voice !== lastVoice) document.body.style.setProperty("--voice", (lastVoice = voice));

  const size = Math.round(ring.clientWidth * devicePixelRatio);
  if (!size) return;
  if (ring.width !== size) ring.width = ring.height = size;
  brush.clearRect(0, 0, size, size);
  brush.strokeStyle = getComputedStyle(document.body).getPropertyValue("--wave");
  brush.lineCap = "round";
  brush.lineWidth = size * 0.012;
  for (let i = 0; i < BARS; i++) {
    const target = history[Math.min(i, BARS - i)] * (0.7 + 0.3 * Math.abs(Math.sin(i * 2.4)));
    heights[i] += (target - heights[i]) * 0.35;
    const angle = (i / BARS) * Math.PI * 2 - Math.PI / 2;
    const inner = size * 0.335;
    const outer = inner + size * (0.012 + heights[i] * 0.13);
    brush.beginPath();
    brush.moveTo(size / 2 + Math.cos(angle) * inner, size / 2 + Math.sin(angle) * inner);
    brush.lineTo(size / 2 + Math.cos(angle) * outer, size / 2 + Math.sin(angle) * outer);
    brush.stroke();
  }
}
requestAnimationFrame(draw);

async function poll() {
  try {
    render(await window.__TAURI__.core.invoke("state"));
  } finally {
    setTimeout(poll, 50);
  }
}
poll();
