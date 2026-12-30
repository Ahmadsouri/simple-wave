import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { getCurrentWindow } from "@tauri-apps/api/window";
import QRCode from "qrcode";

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
const copyPairLink = $("copy-pair-link");
const toast = $("toast");
const deviceSelect = $("device-select");
let running = false;
let selectedBitrate = 96000;
let toastTimer;

deviceSelect.addEventListener("change", () => {
  const selectedDevice = deviceSelect.selectedOptions[0];
  if (selectedDevice) {
    $("device-hint").textContent = `Captures audio from ${selectedDevice.textContent}.`;
  }
});

const desktopWindow = getCurrentWindow();
$("minimize-window").addEventListener("click", () => desktopWindow.minimize());
$("maximize-window").addEventListener("click", async () => {
  await desktopWindow.toggleMaximize();
  updateMaximizeButton();
});
$("close-window").addEventListener("click", () => desktopWindow.close());
function updateMaximizeButton() {
  desktopWindow.isMaximized().then((maximized) => {
    $("maximize-window").textContent = maximized ? "❐" : "□";
    $("maximize-window").setAttribute("aria-label", maximized ? "Restore" : "Maximize");
  });
}
updateMaximizeButton();
desktopWindow.onResized(updateMaximizeButton);
document.querySelector(".topbar").addEventListener("dblclick", (event) => {
  if (!event.target.closest("button, a")) desktopWindow.toggleMaximize();
});

const tabs = [
  { button: $("tab-stream"), panel: $("stream-view") },
  { button: $("tab-connect"), panel: $("connect-view") },
];
tabs.forEach(({ button, panel }) => {
  button.addEventListener("click", () => {
    tabs.forEach(({ button: itemButton, panel: itemPanel }) => {
      const active = itemPanel === panel;
      itemButton.classList.toggle("active", active);
      itemButton.setAttribute("aria-selected", String(active));
      itemPanel.hidden = !active;
      itemPanel.classList.toggle("active", active);
    });
  });
});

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

function invokeWithTimeout(command, args = {}, timeoutMs = 5000) {
  let timer;
  return Promise.race([
    invoke(command, args),
    new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error(`${command} did not respond in time.`)), timeoutMs);
    }),
  ]).finally(() => clearTimeout(timer));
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
copyPairLink.addEventListener("click", () => copyValue(copyPairLink.dataset.copy, "Pairing link"));

startButton.addEventListener("click", async () => {
  startButton.disabled = true;
  try {
    if (running) {
      await invoke("stop_stream");
      running = false;
      deviceSelect.disabled = false;
      document.querySelectorAll(".quality-option").forEach((option) => {
        option.disabled = false;
      });
      sessionKey.textContent = "Start a stream to create a key";
      sessionKey.dataset.copy = "";
      copyKey.disabled = true;
      copyPairLink.disabled = true;
      copyPairLink.dataset.copy = "";
      $("pairing-qr-wrap").hidden = true;
      $("pairing-qr").getContext("2d").clearRect(0, 0, 144, 144);
      startButton.classList.remove("streaming");
      startButton.innerHTML = '<span class="button-icon">▶</span> Start streaming';
      setStatus("", "Ready when you are", "Audio capture stays off until someone connects.");
    } else {
      const result = await invoke("start_stream", {
        bitrate: selectedBitrate,
        deviceId: deviceSelect.value,
      });
      running = true;
      deviceSelect.disabled = true;
      document.querySelectorAll(".quality-option").forEach((option) => {
        option.disabled = true;
      });
      sessionKey.textContent = result.sessionKey;
      sessionKey.dataset.copy = result.sessionKey;
      copyKey.disabled = false;
      copyPairLink.dataset.copy = `airwave://pair?host=${encodeURIComponent(result.address)}&port=45820&token=${encodeURIComponent(result.sessionKey)}`;
      copyPairLink.disabled = false;
      $("pairing-qr-wrap").hidden = true;
      try {
        await QRCode.toCanvas($("pairing-qr"), copyPairLink.dataset.copy, {
          width: 144,
          margin: 1,
          color: { dark: "#111a25", light: "#ffffff" },
        });
        $("pairing-qr-wrap").hidden = false;
      } catch (error) {
        showToast(`Could not create pairing code: ${String(error)}`);
      }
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
    const startup = await invokeWithTimeout("get_startup_info");
    const endpoint = `udp://${startup.address}:45820`;
    address.textContent = endpoint;
    address.dataset.copy = endpoint;
    copyAddress.disabled = false;
    networkState.innerHTML = '<span class="tiny-dot"></span> Ready on your Wi-Fi network';
    networkState.classList.add("online");
    const devices = await invokeWithTimeout("get_audio_devices");
    const selectedDevice = deviceSelect.value;
    deviceSelect.replaceChildren(...devices.map((device) => {
      const option = document.createElement("option");
      option.value = device.id;
      option.textContent = `${device.name}${device.isDefault ? " · Default" : ""}`;
      return option;
    }));
    if (devices.some((device) => device.id === selectedDevice)) {
      deviceSelect.value = selectedDevice;
    } else if (devices.length > 0) {
      deviceSelect.value = devices.find((device) => device.isDefault)?.id ?? devices[0].id;
    }
    $("device-hint").textContent = devices.length
      ? `Captures audio from ${deviceSelect.selectedOptions[0].textContent}.`
      : "No active playback output found. Connect or enable a Windows audio device.";
    startButton.disabled = devices.length === 0;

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
      $("device-hint").textContent = `${payload.source} · ${payload.rateKbps} kb/s · peak ${payload.peakDbfs.toFixed(0)} dBFS · RMS ${payload.rmsDbfs.toFixed(0)} dBFS · capture drops ${payload.captureDrops} · gaps ${payload.discontinuities}`;
    });
  } catch (error) {
    address.textContent = "Network address unavailable";
    networkState.textContent = String(error);
    setStatus("error", "Desktop app not connected", "Launch Stream App from its desktop window to stream.");
  }
}

initializeDesktop();
