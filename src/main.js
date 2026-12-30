import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";

const $ = (id) => document.getElementById(id);
const startButton = $("start-button");
const statusTitle = $("status-title");
const statusSubtitle = $("status-subtitle");
const statusDot = $("status-dot");
const address = $("server-address");
const sessionKey = $("session-key");
const networkState = $("network-state");
const copyAddress = $("copy-address");
const copyKey = $("copy-key");
const toast = $("toast");
let running = false;
let selectedBitrate = 96000;
let toastTimer;

function setStatus(kind, title, subtitle) {
  statusDot.className = `status-dot ${kind}`;
  statusTitle.textContent = title;
  statusSubtitle.textContent = subtitle;
}

function showToast(message) {
  toast.textContent = message;
  toast.classList.add("visible");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => toast.classList.remove("visible"), 2200);
}

document.querySelectorAll(".quality-option").forEach((button) => {
  button.addEventListener("click", () => {
    if (running) return;
    document.querySelectorAll(".quality-option").forEach((option) => {
      const selected = option === button;
      option.classList.toggle("selected", selected);
      option.setAttribute("aria-checked", String(selected));
    });
    selectedBitrate = Number(button.dataset.bitrate);
  });
});

async function copyValue(value, label) {
  if (!value) return;
  try {
    await navigator.clipboard.writeText(value);
    showToast(`${label} copied to clipboard`);
  } catch {
    showToast("Clipboard access is unavailable");
  }
}

copyAddress.addEventListener("click", () => copyValue(address.dataset.copy, "PC address"));
copyKey.addEventListener("click", () => copyValue(sessionKey.dataset.copy, "Session key"));

startButton.addEventListener("click", async () => {
  startButton.disabled = true;
  try {
    if (running) {
      await invoke("stop_stream");
      running = false;
      sessionKey.textContent = "Start a stream to create a key";
      sessionKey.dataset.copy = "";
      copyKey.disabled = true;
      startButton.classList.remove("streaming");
      startButton.innerHTML = '<span class="button-icon">▶</span> Start streaming';
      setStatus("", "Ready when you are", "Audio capture stays off until someone connects.");
    } else {
      const result = await invoke("start_stream", { bitrate: selectedBitrate });
      running = true;
      sessionKey.textContent = result.sessionKey;
      sessionKey.dataset.copy = result.sessionKey;
      copyKey.disabled = false;
      startButton.classList.add("streaming");
      startButton.innerHTML = '<span class="button-icon">■</span> Stop streaming';
      setStatus("waiting", "Waiting for your phone", "Stream is ready. Audio starts when a receiver joins.");
      showToast("Your private stream is ready");
    }
  } catch (error) {
    setStatus("error", "Could not start", String(error));
    showToast(String(error));
  } finally {
    startButton.disabled = false;
  }
});

async function initializeDesktop() {
  try {
    const startup = await invoke("get_startup_info");
    const endpoint = `udp://${startup.address}:45820`;
    address.textContent = endpoint;
    address.dataset.copy = endpoint;
    copyAddress.disabled = false;
    networkState.innerHTML = '<span class="tiny-dot"></span> Ready on your Wi-Fi network';
    networkState.classList.add("online");
    $("device-hint").textContent = `Capturing the default playback device: ${startup.audioSource}`;

    await listen("stream-status", ({ payload }) => {
      if (payload.state === "connected") {
        setStatus("connected", "Phone connected", "PC audio is streaming live.");
        networkState.innerHTML = '<span class="tiny-dot"></span> Receiver connected';
      } else if (payload.state === "waiting") {
        setStatus("waiting", "Waiting for your phone", "Stream is ready. Audio starts when a receiver joins.");
        networkState.innerHTML = '<span class="tiny-dot"></span> Ready on your Wi-Fi network';
      } else if (payload.state === "error") {
        setStatus("error", "Audio capture stopped", payload.message || "Check the selected playback device.");
        showToast(payload.message || "Audio capture stopped");
      } else if (payload.state === "stopped") {
        setStatus("", "Ready when you are", "Audio capture stays off until someone connects.");
      }
    });

    await listen("stream-stats", ({ payload }) => {
      $("device-hint").textContent = `${payload.rateKbps} kbps sent · ${payload.packets} packets`;
    });
  } catch (error) {
    address.textContent = "Network address unavailable";
    networkState.textContent = String(error);
    setStatus("error", "Desktop app not connected", "Launch Stream App from its desktop window to stream.");
  }
}

initializeDesktop();

$("help-button").addEventListener("click", () => {
  showToast("Stream App streams locally. The Android receiver is a later step.");
});
