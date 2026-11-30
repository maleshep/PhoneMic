"use strict";

// The screen only draws state. The mic, connection and updates live in native code (MainActivity).
const $ = (id) => document.getElementById(id);
const COPY = {
  idle: ["Ready", "Tap to start", "Your voice goes to your PC's virtual mic."],
  connecting: ["Connecting", "Connecting…", ""],
  live: ["Live", "You're live", "Tap to mute. You can turn the screen off."],
  muted: ["Muted", "Muted", "Your PC hears nothing. Tap to unmute."],
};

let state = null;
let confirmForget = null;

window.PhoneMic = {
  render(next) {
    state = next;
    const { mic, update, paired, settings } = next;
    const [chip, headline, hint] = COPY[mic.status];

    document.body.dataset.state = mic.status;
    $("pairing").hidden = !!paired;
    $("live").hidden = !paired;
    $("forget").hidden = !paired;
    $("status").textContent = !paired ? "Not paired" : mic.status === "live" && mic.pc ? "Live · " + mic.pc : chip;
    $("headline").textContent = headline;
    $("hint").textContent = mic.message || hint;
    $("mic").setAttribute("aria-label",
      { idle: "Start microphone", connecting: "Cancel", live: "Mute", muted: "Unmute" }[mic.status]);
    $("stop").hidden = mic.status === "idle";
    $("ping").textContent = mic.ping >= 0 ? mic.ping + " ms" : "–";
    $("buffer").textContent = mic.buffer >= 0 ? mic.buffer + " ms" : "–";
    $("notice").hidden = !next.notice;
    $("notice").textContent = next.notice;
    $("version").textContent = "v" + next.version;

    for (const input of document.querySelectorAll("[data-setting]")) {
      input.checked = settings[input.dataset.setting];
    }
    if (document.activeElement !== $("gain")) showGain(settings.gain);
    showUpdate(update, mic.status !== "idle");
    tick();
  },
};

function showUpdate(update, micOn) {
  const visible = update.state === "downloading" || update.state === "ready";
  $("update").hidden = !visible;
  $("update").disabled = update.state !== "ready";
  if (visible) {
    $("updateTitle").textContent =
      update.state === "ready" ? `Version ${update.version} is ready` : `Downloading ${update.version}`;
    $("updateText").textContent =
      update.state !== "ready" ? update.progress + "%" : micOn ? "Installing will stop your mic." : "Downloaded and checked.";
    $("updateAction").textContent = update.state === "ready" ? "Install" : "";
  }
  $("check").textContent =
    { checking: "Checking…", current: "Up to date", failed: "Update check failed. Retry" }[update.state] || "Check for updates";
}

function showGain(value) {
  $("gain").value = value;
  $("gain").style.setProperty("--fill", value / 3 + "%");
  $("gainValue").textContent = value + "%";
}

function tick() {
  const started = state?.mic.startedAt;
  const seconds = started ? Math.max(0, Math.floor((Date.now() - started) / 1000)) : 0;
  $("time").textContent = `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`;
}
setInterval(tick, 1000);

$("mic").onclick = () => Native.toggle();
$("stop").onclick = () => Native.stop();
$("scan").onclick = () => Native.scan();
$("pairLink").onclick = () => {
  Native.pairLink($("link").value);
  $("link").value = "";
};
$("update").onclick = () => Native.installUpdate();
$("check").onclick = () => Native.checkUpdate();

// Unpairing means scanning again, so ask for a second tap.
$("forget").onclick = () => {
  if (confirmForget) {
    clearTimeout(confirmForget);
    resetForget();
    Native.forget();
  } else {
    $("forget").textContent = "Tap again to unpair";
    confirmForget = setTimeout(resetForget, 3000);
  }
};
function resetForget() {
  confirmForget = null;
  $("forget").textContent = "Unpair";
}

for (const input of document.querySelectorAll("[data-setting]")) {
  input.onchange = () => Native.setSwitch(input.dataset.setting, input.checked);
}
$("gain").oninput = () => {
  showGain(Number($("gain").value));
  Native.setGain(Number($("gain").value));
};
$("gain").onchange = () => $("gain").blur();

// Ring of bars around the button: each new level ripples out from the top.
const canvas = $("ring");
const brush = canvas.getContext("2d");
const BARS = 72;
const history = new Float32Array(BARS / 2 + 1);
const heights = new Float32Array(BARS);
let lastShift = 0;

function draw(time) {
  requestAnimationFrame(draw);
  const size = Math.round(canvas.clientWidth * devicePixelRatio);
  if (!size) return;
  if (canvas.width !== size) canvas.width = canvas.height = size;
  brush.clearRect(0, 0, size, size);

  if (time - lastShift > 30) {
    history.copyWithin(1, 0);
    history[0] = state?.mic.status === "live" ? state.mic.level : 0;
    lastShift = time;
  }

  brush.strokeStyle = getComputedStyle(document.body).getPropertyValue("--tone");
  brush.lineCap = "round";
  brush.lineWidth = size * 0.012;
  for (let i = 0; i < BARS; i++) {
    const distance = Math.min(i, BARS - i);
    const target = history[distance] * (0.7 + 0.3 * Math.abs(Math.sin(i * 2.4)));
    heights[i] += (target - heights[i]) * 0.35;
    const angle = (i / BARS) * Math.PI * 2 - Math.PI / 2;
    const inner = size * 0.335;
    const outer = inner + size * (0.012 + heights[i] * 0.13);
    brush.globalAlpha = 0.28 + heights[i] * 0.72;
    brush.beginPath();
    brush.moveTo(size / 2 + Math.cos(angle) * inner, size / 2 + Math.sin(angle) * inner);
    brush.lineTo(size / 2 + Math.cos(angle) * outer, size / 2 + Math.sin(angle) * outer);
    brush.stroke();
  }
}

requestAnimationFrame(draw);
window.Native?.ready();
