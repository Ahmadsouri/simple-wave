import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { relaunch } from "@tauri-apps/plugin-process";
import { check } from "@tauri-apps/plugin-updater";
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
const previousDevice = $("previous-device");
const nextDevice = $("next-device");
const refreshDevices = $("refresh-devices");
const devicePosition = $("device-position");
const updateDialog = $("update-dialog");
const updateMessage = $("update-message");
const updateNote = $("update-note");
let running = false;
let selectedBitrate = 96000;
let toastTimer;
let audioDevices = [];
let pendingUpdate = null;

deviceSelect.addEventListener("change", () => {
  const selectedDevice = deviceSelect.selectedOptions[0];
  if (selectedDevice) {
    $("device-hint").textContent = `Captures audio from ${selectedDevice.textContent}.`;
  }
  updateDeviceControls();
});

function updateDeviceControls() {
  const index = audioDevices.findIndex((device) => device.id === deviceSelect.value);
  devicePosition.textContent = audioDevices.length
    ? `${index + 1} of ${audioDevices.length} outputs`
    : "No outputs found";
  const canCycle = !running && audioDevices.length > 1;
  previousDevice.disabled = !canCycle;
  nextDevice.disabled = !canCycle;
  refreshDevices.disabled = running;
}

function stepDevice(direction) {
  if (audioDevices.length < 2 || running) return;
  const index = audioDevices.findIndex((device) => device.id === deviceSelect.value);
  const next = (index + direction + audioDevices.length) % audioDevices.length;
  deviceSelect.value = audioDevices[next].id;
  deviceSelect.dispatchEvent(new Event("change"));
}

previousDevice.addEventListener("click", () => stepDevice(-1));
nextDevice.addEventListener("click", () => stepDevice(1));
refreshDevices.addEventListener("click", async () => {
  refreshDevices.disabled = true;
  try {
    await loadAudioDevices();
    showToast("Audio outputs refreshed");
  } catch (error) {
    $("device-hint").textContent = `Could not refresh audio outputs: ${String(error)}`;
    showToast("Could not refresh audio outputs");
  } finally {
    updateDeviceControls();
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

document.querySelectorAll(".card").forEach((card) => {
  card.addEventListener("pointermove", (event) => {
    const bounds = card.getBoundingClientRect();
    card.style.setProperty("--glow-x", `${event.clientX - bounds.left}px`);
    card.style.setProperty("--glow-y", `${event.clientY - bounds.top}px`);
  });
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

function setRunningControls(isRunning) {
  running = isRunning;
  deviceSelect.disabled = isRunning;
  document.querySelectorAll(".quality-option").forEach((option) => {
    option.disabled = isRunning;
  });
  updateDeviceControls();
  startButton.classList.toggle("streaming", isRunning);
  startButton.innerHTML = isRunning
    ? '<span class="button-icon">■</span> Stop stream'
    : '<span class="button-icon">▶</span> Start stream';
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

function openUpdateDialog(update) {
  pendingUpdate = update;
  $("update-title").textContent = update.status === "mockAvailable"
    ? "Online update test"
    : `Simple Wave ${update.version} is ready`;
  updateMessage.textContent = update.status === "mockAvailable"
    ? "This simulates an online check finding an update. No server is contacted."
    : `Version ${update.version} is available. Update Simple Wave now?`;
  updateNote.textContent = update.status === "mockAvailable"
    ? "Test only: Yes exercises consent; no update is downloaded or installed."
    : update.notes || "Your current settings and stream preferences will be kept.";
  $("update-confirm").textContent = update.status === "mockAvailable"
    ? "Yes, simulate update"
    : "Yes, update";
  updateDialog.showModal();
}

$("check-updates").addEventListener("click", async (event) => {
  const button = event.currentTarget;
  button.disabled = true;
  button.textContent = "Checking…";
  try {
    if (import.meta.env.DEV) {
      openUpdateDialog({
        status: "mockAvailable",
        version: `${import.meta.env.VITE_APP_VERSION ?? "development"}-offline-test`,
      });
    } else if (import.meta.env.VITE_SIMPLE_WAVE_UPDATE_ENABLED !== "true") {
      showToast("Updates are not configured for this build");
    } else {
      const update = await check({ timeout: 30000 });
      if (update) {
        openUpdateDialog({
          status: "available",
          version: update.version,
          notes: update.body,
          updater: update,
        });
      } else {
        showToast("Simple Wave is up to date");
      }
    }
  } catch (error) {
    showToast(`Could not check for updates: ${String(error)}`);
  } finally {
    button.disabled = false;
    button.textContent = "Check for updates";
  }
});

$("update-cancel").addEventListener("click", () => {
  pendingUpdate = null;
  updateDialog.close();
});

$("update-confirm").addEventListener("click", async () => {
  if (!pendingUpdate) return;
  const update = pendingUpdate;
  updateDialog.close();
  pendingUpdate = null;
  try {
    if (update.status === "mockAvailable") {
      showToast("Simulation accepted. No update was installed.");
      return;
    }
    showToast("Downloading and installing update…");
    await update.updater.downloadAndInstall();
    await relaunch();
  } catch (error) {
    showToast(`Update could not be installed: ${String(error)}`);
  }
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
      setRunningControls(false);
      sessionKey.textContent = "Start a stream to create a key";
      sessionKey.dataset.copy = "";
      copyKey.disabled = true;
      copyPairLink.disabled = true;
      copyPairLink.dataset.copy = "";
      $("pairing-qr-wrap").hidden = true;
      $("pairing-qr").getContext("2d").clearRect(0, 0, 144, 144);
      setStatus("", "Ready when you are", "Audio capture stays off until someone connects.");
    } else {
      const result = await invoke("start_stream", {
        bitrate: selectedBitrate,
        deviceId: deviceSelect.value,
      });
      setRunningControls(true);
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
  } catch (error) {
    address.textContent = "Network address unavailable";
    networkState.textContent = String(error);
    setStatus("error", "Network address unavailable", "Connect this PC to Wi-Fi or Ethernet, then try again.");
  }

  try {
    await loadAudioDevices();
  } catch (error) {
    const option = document.createElement("option");
    option.value = "";
    option.textContent = "Audio outputs could not be loaded";
    deviceSelect.replaceChildren(option);
    deviceSelect.disabled = true;
    startButton.disabled = true;
    $("device-hint").textContent = `Could not load audio outputs: ${String(error)}`;
    setStatus("error", "Audio outputs unavailable", "Refresh the output list to try again.");
    updateDeviceControls();
  }

  try {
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
        setRunningControls(false);
        sessionKey.textContent = "Start a stream to create a key";
        sessionKey.dataset.copy = "";
        copyKey.disabled = true;
        copyPairLink.disabled = true;
        copyPairLink.dataset.copy = "";
        $("pairing-qr-wrap").hidden = true;
        $("pairing-qr").getContext("2d").clearRect(0, 0, 144, 144);
        $("device-hint").textContent = deviceSelect.selectedOptions[0]
          ? `Captures audio from ${deviceSelect.selectedOptions[0].textContent}.`
          : "Choose the output where your PC audio is playing.";
        setStatus("", "Ready when you are", "Audio capture stays off until someone connects.");
      }
    });
  } catch (error) {
    showToast(`Could not monitor stream status: ${String(error)}`);
  }

  try {
    await listen("stream-stats", ({ payload }) => {
      $("device-hint").textContent = `${payload.source} · ${payload.rateKbps} kb/s · peak ${payload.peakDbfs.toFixed(0)} dBFS · RMS ${payload.rmsDbfs.toFixed(0)} dBFS · capture drops ${payload.captureDrops} · gaps ${payload.discontinuities}`;
    });
  } catch (error) {
    showToast(`Could not monitor stream stats: ${String(error)}`);
  }
}

async function loadAudioDevices() {
  const selectedDevice = deviceSelect.value;
  audioDevices = await invokeWithTimeout("get_audio_devices");
  deviceSelect.replaceChildren(...audioDevices.map((device) => {
    const option = document.createElement("option");
    option.value = device.id;
    option.textContent = `${device.name}${device.isDefault ? " · Default" : ""}`;
    return option;
  }));
  if (audioDevices.some((device) => device.id === selectedDevice)) {
    deviceSelect.value = selectedDevice;
  } else if (audioDevices.length > 0) {
    deviceSelect.value = audioDevices.find((device) => device.isDefault)?.id ?? audioDevices[0].id;
  } else {
    const option = document.createElement("option");
    option.value = "";
    option.textContent = "No active playback outputs";
    deviceSelect.append(option);
  }
  $("device-hint").textContent = audioDevices.length
    ? `Captures audio from ${deviceSelect.selectedOptions[0].textContent}.`
    : "Connect or enable a Windows audio device, then refresh this list.";
  deviceSelect.disabled = running;
  startButton.disabled = audioDevices.length === 0;
  updateDeviceControls();
}

initializeDesktop();
