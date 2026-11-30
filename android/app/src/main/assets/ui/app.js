"use strict";

// The screen only draws state. The mic, connection and updates live in native code (MainActivity).
const $ = (id) => document.getElementById(id);
const COPY = {
  idle: ["Tap to start", "Your voice goes to your computer's virtual mic."],
  connecting: ["Connecting", ""],
  live: ["You're live", "Tap to mute. You can turn the screen off."],
  muted: ["Muted", "Your computer hears nothing. Tap to unmute."],
};

let state = null;
let sheet = null;
let confirmRemove = null;
let listKey = "";

window.PhoneMic = {
  render(next) {
    const added = state && next.computers.length > state.computers.length;
    state = next;
    const { mic, update, computers, settings } = next;
    const [headline, hint] = COPY[mic.status];
    const current = computers.find((c) => c.selected);

    document.body.dataset.state = mic.status;
    $("pairing").hidden = !!current;
    $("live").hidden = !current;
    $("switcher").hidden = !current;
    $("headline").textContent = headline;
    $("hint").textContent = mic.message || hint;
    $("mic").setAttribute("aria-label",
      { idle: "Start microphone", connecting: "Cancel", live: "Mute", muted: "Unmute" }[mic.status]);
    $("stop").disabled = mic.status === "idle";
    $("notice").hidden = !next.notice;
    $("notice").textContent = next.notice;
    $("version").textContent = "Version " + next.version;

    for (const input of document.querySelectorAll("[data-setting]")) {
      input.checked = settings[input.dataset.setting];
    }
    if (document.activeElement !== $("gain")) showGain(settings.gain);
    showComputers(computers);
    showUpdate(update, mic.status !== "idle");
    showMeta();
    if (added) close();
  },

  /** The phone's back gesture closes an open panel. */
  back: () => close(),
};

function showComputers(computers) {
  const key = JSON.stringify(computers);
  if (key === listKey) return; // rebuilding on every meter update would eat taps
  listKey = key;
  showSwitcher(computers);
  $("computers").replaceChildren(...computers.map((c) => {
    const row = document.createElement("li");
    const button = document.createElement("button");
    const text = document.createElement("span");
    const detail = document.createElement("small");
    text.textContent = c.label;
    detail.textContent = c.host;
    text.append(detail);
    button.type = "button";
    button.setAttribute("aria-current", c.selected);
    button.append(text, document.createElement("b"));
    if (c.selected) button.className = "lens";
    button.onclick = () => Native.selectComputer(c.id);
    row.append(button);
    return row;
  }));
  const current = computers.find((c) => c.selected);
  $("edit").hidden = !current;
  if (document.activeElement !== $("newName")) $("newName").value = current ? current.label : "";
}

let lensAt = 0;

/**
 * With exactly two computers, both sit side by side and the lens slides between them.
 * Otherwise one bar shows the current one. Tapping the selected name opens the list.
 */
function showSwitcher(computers) {
  const current = computers.find((c) => c.selected);
  const shown = computers.length === 2 ? computers : current ? [current] : [];
  const lens = document.createElement("div");
  lens.id = "pill";
  lens.className = "lens";
  lens.style.width = `calc((100% - 8px) / ${shown.length || 1})`;
  lens.style.transform = `translateX(${lensAt * 100}%)`;

  $("switcher").replaceChildren(lens, ...shown.map((c) => {
    const button = document.createElement("button");
    const name = document.createElement("span");
    name.textContent = c.label;
    button.type = "button";
    button.setAttribute("aria-current", c.selected);
    if (c.selected) {
      button.append(document.createElement("i"), name);
      button.insertAdjacentHTML("beforeend", '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M7 10l5 5 5-5"/></svg>');
      button.setAttribute("aria-haspopup", "dialog");
      button.onclick = () => open("computerSheet");
    } else {
      button.append(name);
      button.onclick = () => Native.selectComputer(c.id);
    }
    return button;
  }));

  lensAt = Math.max(0, shown.findIndex((c) => c.selected));
  lens.getBoundingClientRect(); // start from the old spot, so it slides
  lens.style.transform = `translateX(${lensAt * 100}%)`;
}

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
    { checking: "Checking…", current: "Up to date", failed: "Check failed. Retry" }[update.state] || "Check for updates";
}

function showGain(value) {
  $("gain").value = value;
  $("gain").style.setProperty("--fill", value / 3 + "%");
  $("gainValue").textContent = value + "%";
}

/** One quiet line: how long you've been on, and the delay once connected. */
function showMeta() {
  const mic = state?.mic;
  if (!mic?.startedAt) return ($("meta").textContent = "");
  const seconds = Math.max(0, Math.floor((Date.now() - mic.startedAt) / 1000));
  const parts = [`${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, "0")}`];
  if (mic.ping >= 0) parts.push(`${mic.ping} ms network`);
  if (mic.buffer >= 0) parts.push(`${mic.buffer} ms buffer`);
  $("meta").textContent = parts.join("  ·  ");
}
setInterval(showMeta, 1000);

function open(id) {
  close();
  sheet = $(id);
  sheet.hidden = $("scrim").hidden = false;
  Native.sheet(true);
}

function close() {
  if (!sheet) return;
  document.activeElement?.blur();
  sheet.hidden = $("scrim").hidden = true;
  sheet = null;
  resetRemove();
  Native.sheet(false);
}

$("mic").onclick = () => Native.toggle();
$("stop").onclick = () => Native.stop();
$("scan").onclick = () => Native.scan();
$("add").onclick = () => { close(); Native.scan(); };
$("voiceOpen").onclick = () => open("voiceSheet");
$("pasteOpen").onclick = () => open("pasteSheet");
$("scrim").onclick = close;
$("update").onclick = () => Native.installUpdate();
$("check").onclick = () => Native.checkUpdate();
$("pairLink").onclick = () => {
  Native.pairLink($("link").value);
  $("link").value = "";
  close();
};
$("rename").onclick = () => {
  $("newName").blur();
  Native.renameComputer($("newName").value);
};

// Removing means scanning again, so ask for a second tap.
$("remove").onclick = () => {
  if (!confirmRemove) {
    $("remove").textContent = "Tap again to remove";
    confirmRemove = setTimeout(resetRemove, 3000);
    return;
  }
  resetRemove();
  close();
  Native.removeComputer();
};
function resetRemove() {
  clearTimeout(confirmRemove);
  confirmRemove = null;
  $("remove").textContent = "Remove";
}

// Drag a panel down to dismiss it, like a native bottom sheet.
for (const panel of document.querySelectorAll(".sheet")) {
  let from = null;
  panel.addEventListener("pointerdown", (event) => {
    from = event.target.closest("button, input, label, ul") ? null : event.clientY;
    if (from !== null) panel.setPointerCapture(event.pointerId);
  });
  panel.addEventListener("pointermove", (event) => {
    if (from !== null) panel.style.translate = `0 ${Math.max(0, event.clientY - from)}px`;
  });
  const end = (event) => {
    if (from === null) return;
    const far = event.type === "pointerup" && event.clientY - from > 80;
    from = null;
    panel.style.translate = "";
    if (far) close();
  };
  panel.addEventListener("pointerup", end);
  panel.addEventListener("pointercancel", end);
}

document.addEventListener("contextmenu", (event) => event.preventDefault());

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
let swell = 0;
let lastVoice = "0";

function draw(time) {
  requestAnimationFrame(draw);
  const size = Math.round(canvas.clientWidth * devicePixelRatio);
  if (!size) return;
  if (canvas.width !== size) canvas.width = canvas.height = size;
  brush.clearRect(0, 0, size, size);

  const level = state?.mic.status === "live" ? state.mic.level : 0;
  if (time - lastShift > 30) {
    history.copyWithin(1, 0);
    history[0] = level;
    lastShift = time;
  }
  // The button and the light behind the glass breathe with the voice.
  swell += (level - swell) * 0.2;
  const voice = swell < 0.005 ? "0" : swell.toFixed(2);
  if (voice !== lastVoice) document.body.style.setProperty("--voice", (lastVoice = voice));

  brush.strokeStyle = getComputedStyle(document.body).getPropertyValue("--wave");
  brush.lineCap = "round";
  brush.lineWidth = size * 0.012;
  for (let i = 0; i < BARS; i++) {
    const distance = Math.min(i, BARS - i);
    const target = history[distance] * (0.7 + 0.3 * Math.abs(Math.sin(i * 2.4)));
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
window.Native?.ready();
