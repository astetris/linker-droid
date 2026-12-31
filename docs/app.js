import { initializeApp } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-app.js";
import {
  getAuth, onAuthStateChanged, signInWithEmailAndPassword, createUserWithEmailAndPassword,
  signInWithPopup, signInWithRedirect, getRedirectResult, GoogleAuthProvider, signOut
} from "https://www.gstatic.com/firebasejs/10.12.2/firebase-auth.js";
import {
  getFirestore, collection, doc, setDoc, addDoc, deleteDoc, getDocs, getDoc,
  onSnapshot, query, where, orderBy, limit, serverTimestamp
} from "https://www.gstatic.com/firebasejs/10.12.2/firebase-firestore.js";

const firebaseConfig = {
  apiKey: "AIzaSyDMj3ERNp3nAHF0YzbXs_vc41shgTv8ZJg",
  authDomain: "linker-droid.firebaseapp.com",
  projectId: "linker-droid",
  storageBucket: "linker-droid.firebasestorage.app",
  messagingSenderId: "447858658087"
};

const REPO_API = "https://api.github.com/repos/astetris/linker-droid/releases/latest";
const DEFAULT_ACCESS_PASS = "1246";
const DEFAULT_ADMIN_PASS = "admin1246";

const $ = (id) => document.getElementById(id);

function showWebError(msg) {
  const b = $("webErrorBanner"), t = $("webErrorText");
  if (b && t) { t.textContent = "⚠️ " + msg; b.classList.remove("hidden"); }
}
if ($("webErrorClose")) $("webErrorClose").onclick = () => $("webErrorBanner")?.classList.add("hidden");
window.addEventListener("error", (e) => showWebError(e.message || "実行エラー"));
window.addEventListener("unhandledrejection", (e) => showWebError(e.reason?.message || String(e.reason || "非同期エラー")));

const app = initializeApp(firebaseConfig);
const auth = getAuth(app);
const db = getFirestore(app);
const googleProvider = new GoogleAuthProvider();

if ("caches" in window) {
  caches.keys().then((ks) => ks.forEach((k) => { if (k !== "linkerdroid-web-v1.8.1") caches.delete(k); })).catch(() => {});
}
if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("./sw.js?v=1.8.1").then((reg) => { try { reg.update(); } catch {} }).catch(() => {});
}

let toastTimer;
function showToast(msg) {
  const el = $("toast");
  if (!el) return;
  el.textContent = msg;
  el.classList.add("show");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove("show"), 2600);
}
function escapeHtml(s) {
  return String(s ?? "").replace(/[&<>"']/g, (m) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[m]));
}

// 端末ID・OS・機種名自動判定＋ニックネーム
let webSessionId = localStorage.getItem("ld_web_session_id");
if (!webSessionId) {
  webSessionId = "web_" + Math.random().toString(36).slice(2, 10) + Date.now().toString(36).slice(-4);
  localStorage.setItem("ld_web_session_id", webSessionId);
}
let detectedModelInfo = { model: "Web Browser", os: "Unknown OS" };

function getDeviceTypeIcon(deviceType, platform) {
  if (deviceType === "tablet") return "📲";
  if (deviceType === "pc") return "💻";
  if (deviceType === "phone") return "📱";
  return platform === "android" ? "📱" : "💻";
}

function getDeviceTypeLabel(deviceType) {
  if (deviceType === "tablet") return "タブレット";
  if (deviceType === "pc") return "PC";
  return "スマホ";
}

async function detectDetailedDevice() {
  const ua = navigator.userAgent || "";
  let browser = "Browser";
  if (/Edg\//i.test(ua) || /EdgA\//i.test(ua) || /EdgiOS\//i.test(ua)) browser = "Edge";
  else if (/OPR\//i.test(ua) || /Opera/i.test(ua)) browser = "Opera";
  else if (/Vivaldi/i.test(ua)) browser = "Vivaldi";
  else if (/SamsungBrowser/i.test(ua)) browser = "Samsung Browser";
  else if (/Firefox\//i.test(ua) || /FxiOS\//i.test(ua)) browser = "Firefox";
  else if (/Chrome\//i.test(ua) || /CriOS\//i.test(ua)) browser = (navigator.brave ? "Brave" : "Chrome");
  else if (/Safari\//i.test(ua)) browser = "Safari";

  const touchPts = navigator.maxTouchPoints || 0;
  const minDim = Math.min(window.screen?.width || 0, window.screen?.height || 0);
  const maxDim = Math.max(window.screen?.width || 0, window.screen?.height || 0);

  let os = "Unknown OS";
  let deviceType = "pc";
  let rawModel = "";

  const isIpadDesktopUa = /Macintosh/i.test(ua) && touchPts > 1;
  if (/iPad/i.test(ua) || isIpadDesktopUa) {
    deviceType = "tablet";
    const m = ua.match(/OS (\d+[_\.]\d+)/i);
    os = m ? `iPadOS ${m[1].replace("_", ".")}` : "iPadOS";
    rawModel = "Apple iPad";
  } else if (/iPhone/i.test(ua)) {
    deviceType = "phone";
    const m = ua.match(/iPhone OS (\d+[_\.]\d+)/i);
    os = m ? `iOS ${m[1].replace("_", ".")}` : "iOS";
    rawModel = "Apple iPhone";
  } else if (/Android/i.test(ua)) {
    const isMobileUa = /Mobile/i.test(ua);
    deviceType = (!isMobileUa || minDim >= 600) ? "tablet" : "phone";
    const vMatch = ua.match(/Android\s+([0-9\.]+)/i);
    os = vMatch ? `Android ${vMatch[1]}` : "Android";
    const mMatch = ua.match(/Android [^;]+;\s*([^;\)]+?)(?:\s+Build\/|;|\))/i);
    if (mMatch && mMatch[1] && mMatch[1].trim() !== "K" && !/^Linux/i.test(mMatch[1].trim())) {
      rawModel = mMatch[1].trim();
    } else {
      rawModel = deviceType === "tablet" ? "Android タブレット" : "Android スマホ";
    }
  } else if (/CrOS/i.test(ua)) {
    deviceType = (touchPts > 0 && minDim >= 600 && maxDim <= 1400) ? "tablet" : "pc";
    os = "ChromeOS";
    rawModel = "Chromebook";
  } else if (/Windows NT/i.test(ua)) {
    deviceType = "pc";
    os = /Windows NT 10\.0/i.test(ua) ? "Windows 10/11" : "Windows";
    rawModel = "Windows PC";
  } else if (/Macintosh|Mac OS X/i.test(ua)) {
    deviceType = "pc";
    const m = ua.match(/Mac OS X (\d+[_\.]\d+)/i);
    os = m ? `macOS ${m[1].replace("_", ".")}` : "macOS";
    rawModel = "Mac";
  } else if (/Linux/i.test(ua)) {
    deviceType = "pc";
    os = "Linux";
    rawModel = "Linux PC";
  } else {
    rawModel = "Web端末";
  }

  let archTag = "";
  try {
    if (navigator.userAgentData?.getHighEntropyValues) {
      const h = await navigator.userAgentData.getHighEntropyValues([
        "model", "platform", "platformVersion", "architecture", "bitness", "formFactors"
      ]);
      const ff = Array.isArray(h.formFactors) ? h.formFactors.map((x) => String(x).toLowerCase()) : [];
      if (ff.includes("tablet")) deviceType = "tablet";
      else if (ff.includes("mobile")) deviceType = "phone";
      else if (ff.includes("desktop")) deviceType = "pc";

      if (h.model && h.model.trim()) {
        rawModel = h.model.trim();
      }
      if (h.platform) {
        const pv = (h.platformVersion || "").trim();
        const major = parseInt(pv.split(".")[0] || "0", 10);
        if (h.platform === "Windows") {
          os = major >= 13 ? "Windows 11" : (major >= 1 ? "Windows 10" : "Windows");
          if (rawModel === "Windows PC") rawModel = `${os} PC`;
        } else if (h.platform === "macOS") {
          os = pv ? `macOS ${pv.split(".").slice(0, 2).join(".")}` : "macOS";
        } else if (h.platform === "Android") {
          os = pv ? `Android ${pv.split(".")[0]}` : os;
        } else {
          os = pv ? `${h.platform} ${pv.split(".")[0]}` : h.platform;
        }
      }
      if (deviceType === "pc" && h.architecture) {
        const arch = String(h.architecture).toLowerCase();
        const bits = h.bitness ? String(h.bitness) : "";
        if (arch.includes("arm")) archTag = bits ? `ARM${bits}` : "ARM";
        else if (arch.includes("x86")) archTag = bits === "64" ? "x64" : "x86";
      }
    }
  } catch {}

  const detailedName = archTag ? `${rawModel} [${archTag}] (${browser})` : `${rawModel} (${browser})`;
  const typeLabel = getDeviceTypeLabel(deviceType);
  const typeIcon = getDeviceTypeIcon(deviceType, "web");
  detectedModelInfo = {
    model: detailedName,
    detailedName,
    os,
    deviceType,
    deviceTypeLabel: typeLabel,
    browser
  };
  updateWebDetectedDeviceLabel();
}
detectDetailedDevice();

function getMySavedNickname() {
  return (localStorage.getItem("ld_web_nickname") || "").trim();
}

function getMyNicknameUpdatedAt() {
  return parseInt(localStorage.getItem("ld_web_nickname_ts") || "0", 10) || 0;
}

function updateWebDetectedDeviceLabel() {
  const el = $("webDetectedDeviceInfo");
  if (!el) return;
  const detailed = detectedModelInfo.detailedName || detectedModelInfo.model || "Web端末";
  const typeLabel = detectedModelInfo.deviceTypeLabel || getDeviceTypeLabel(detectedModelInfo.deviceType);
  const typeIcon = getDeviceTypeIcon(detectedModelInfo.deviceType, "web");
  const os = detectedModelInfo.os || "";
  const nick = getMySavedNickname();
  const nickStr = nick ? ` ｜ あだ名：${nick}` : " ｜ あだ名：未設定";
  el.textContent = `${typeIcon} ${typeLabel}：${detailed}${os ? " / " + os : ""}${nickStr}`;
}

function setMyLocalNickname(nick, ts = Date.now()) {
  const cleaned = (nick || "").trim();
  localStorage.setItem("ld_web_nickname", cleaned);
  localStorage.setItem("ld_web_nickname_ts", String(ts));
  if ($("webNicknameInput") && document.activeElement !== $("webNicknameInput")) {
    $("webNicknameInput").value = cleaned;
  }
  updateWebDetectedDeviceLabel();
}

function getMyDisplayName() {
  const nick = getMySavedNickname();
  const detailed = detectedModelInfo.detailedName || detectedModelInfo.model;
  if (nick && nick.toLowerCase() !== detailed.toLowerCase()) {
    return `${nick} (${detailed})`;
  }
  return detailed;
}

function getMyViewerName() {
  return getMySavedNickname() || detectedModelInfo.detailedName || detectedModelInfo.model;
}

async function sha256Hex(str) {
  const buf = new TextEncoder().encode(str);
  const hashBuf = await crypto.subtle.digest("SHA-256", buf);
  return Array.from(new Uint8Array(hashBuf)).map((b) => b.toString(16).padStart(2, "0")).join("");
}
const hashAccessPass = (plain) => plain ? sha256Hex("ld_access_v1:" + plain) : Promise.resolve("");
const hashAdminPass = (plain) => plain ? sha256Hex("ld_admin_v1:" + plain) : Promise.resolve("");

const themeSelect = $("themeSelect");
const savedTheme = localStorage.getItem("ld_theme") || "dark";
document.documentElement.setAttribute("data-theme", savedTheme);
themeSelect.value = savedTheme;
themeSelect.onchange = () => {
  document.documentElement.setAttribute("data-theme", themeSelect.value);
  localStorage.setItem("ld_theme", themeSelect.value);
};

// ===== 🎫 招待リンク (?invite=CODE) 判定 =====
const urlParams = new URLSearchParams(location.search);
const inviteCodeParam = (urlParams.get("invite") || "").trim().toUpperCase();

let currentUser = null;
let devices = [];
let allSessions = [];
let unlockedDeviceId = null;
let unlockedPassHash = "";
let sharedAccessPassHash = "";
let sharedAdminPassHash = "";
let sharedNotice = "";
let sharedLatestVersion = "1.8.1";
let defaultAccessPassHash = "";
hashAccessPass(DEFAULT_ACCESS_PASS).then((h) => { defaultAccessPassHash = h; }).catch(() => {});
let pendingGateDevice = null;
let myInvites = [];

let unsubs = [];
let deviceUnsubs = [];
let sessionHbTimer = null;
let allNotifs = [];
let allApps = [];
let mutedPkgs = new Set(JSON.parse(localStorage.getItem("ld_muted_pkgs") || "[]"));
let lastNotifId = null;
let systemConfigCache = { notice: "", latestVersion: "1.8.1", adminPassHash: "" };
let adminModeOn = (localStorage.getItem("ld_admin_mode_on") === "1");
let volLockUntil = 0;

// WebRTC 状態
let rtcPc = null, rtcCtrlDc = null, rtcBgmDc = null;
let rtcUnsubs = [], statsTimer = null;
let prevBytes = 0, prevStatsTs = 0;
let activeSessionId = "", activeSessionMode = "screen";
let webBgmOn = true, webMicOn = false, webCamOn = false;
let webCamFacing = "user", liveCamFacing = "back";
let webViewOnly = false, webPointerOn = false, webHostAllowsRemote = true, webHostPrivacyOn = false;
let webHostNeedsVoice = false, webHostNeedsCam = false;
let webAudioCtx = null, webNextPlayTime = 0;
let webMicTrack = null, webCamTrack = null, webCamSender = null, webMicSender = null;
let pointerHideTimer = null;

// 録画用
let mediaRecorder = null;
let recordedChunks = [];
let isRecording = false;

function isOnline(d) {
  if (!d || !d.online) return false;
  const ts = d.lastSeen?.toMillis ? d.lastSeen.toMillis() : 0;
  return (Date.now() - ts) < 95000;
}
function isSessionOnline(s) {
  if (!s || !s.online) return false;
  const ts = s.lastSeen?.toMillis ? s.lastSeen.toMillis() : 0;
  return (Date.now() - ts) < 120000;
}
function getExpectedAccessHashSync(d) {
  return sharedAccessPassHash || d?.accessPassHash || defaultAccessPassHash || "";
}
function getActiveDevice() {
  if (!unlockedDeviceId) return null;
  const d = devices.find((x) => x.id === unlockedDeviceId) || null;
  if (!d) return null;
  const expected = getExpectedAccessHashSync(d);
  if (d.accessPassEnabled && expected && unlockedPassHash !== expected) {
    lockWorkspace("共通アクセスパスワードが変更されました。再認証してください。");
    return null;
  }
  return d;
}

// ===== 画面スクショ＆ブラウザ動画録画ユーティリティ =====
function takeVideoScreenshot(videoEl, prefix = "LinkerDroid") {
  if (!videoEl || !videoEl.videoWidth) return showToast("映像の受信待ちです");
  const canvas = document.createElement("canvas");
  canvas.width = videoEl.videoWidth;
  canvas.height = videoEl.videoHeight;
  canvas.getContext("2d").drawImage(videoEl, 0, 0, canvas.width, canvas.height);
  const a = document.createElement("a");
  a.href = canvas.toDataURL("image/png");
  a.download = `${prefix}_${Date.now()}.png`;
  a.click();
  showToast("📸 スクショを保存しました！");
}

function toggleVideoRecording(videoEl, btnEl, prefix = "LinkerDroid") {
  if (isRecording && mediaRecorder) {
    try { mediaRecorder.stop(); } catch {}
    isRecording = false;
    btnEl.textContent = "⏺ 録画";
    btnEl.classList.remove("danger");
    return;
  }
  if (!videoEl || !videoEl.srcObject) return showToast("映像の受信開始後に録画できます");
  if (typeof MediaRecorder === "undefined") return showToast("このブラウザは録画に対応していません");
  try {
    const stream = videoEl.srcObject;
    const candidates = ["video/webm;codecs=vp9", "video/webm;codecs=vp8", "video/webm", "video/mp4"];
    const mimeType = candidates.find((m) => MediaRecorder.isTypeSupported(m)) || "";
    recordedChunks = [];
    mediaRecorder = mimeType ? new MediaRecorder(stream, { mimeType }) : new MediaRecorder(stream);
    mediaRecorder.ondataavailable = (e) => { if (e.data && e.data.size > 0) recordedChunks.push(e.data); };
    mediaRecorder.onstop = () => {
      const ext = (mimeType && mimeType.includes("mp4")) ? "mp4" : "webm";
      const blob = new Blob(recordedChunks, { type: mimeType || "video/webm" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = `${prefix}_rec_${Date.now()}.${ext}`;
      a.click();
      setTimeout(() => URL.revokeObjectURL(url), 5000);
      showToast(`💾 録画を保存しました (.${ext})`);
    };
    mediaRecorder.start(500);
    isRecording = true;
    btnEl.textContent = "⏹ 録画停止";
    btnEl.classList.add("danger");
    showToast("⏺ 録画を開始しました");
  } catch (e) {
    showToast("録画開始エラー: " + e.message);
  }
}

function showPointerOnStage(videoEl, dotEl, labelEl, rx, ry, label) {
  if (!videoEl || !dotEl) return;
  const stage = videoEl.parentElement;
  const sr = stage.getBoundingClientRect();
  const vr = videoEl.getBoundingClientRect();
  const vw = videoEl.videoWidth || vr.width || 1, vh = videoEl.videoHeight || vr.height || 1;
  const va = vw / vh, ba = vr.width / (vr.height || 1);
  let dw, dh, lx, ty;
  if (va > ba) { dw = vr.width; dh = vr.width / va; lx = 0; ty = (vr.height - dh) / 2; }
  else { dh = vr.height; dw = vr.height * va; ty = 0; lx = (vr.width - dw) / 2; }
  const px = (vr.left - sr.left) + lx + dw * rx;
  const py = (vr.top - sr.top) + ty + dh * ry;
  dotEl.style.left = `${px}px`;
  dotEl.style.top = `${py}px`;
  labelEl.textContent = label || "ここ";
  dotEl.classList.remove("hidden");
  clearTimeout(pointerHideTimer);
  pointerHideTimer = setTimeout(() => dotEl.classList.add("hidden"), 2500);
}

// =========================================================================
// 🎫 ゲスト招待リンクモード（?invite=CODE が指定されている場合はログイン不要）
// =========================================================================
if (inviteCodeParam) {
  $("authView").classList.add("hidden");
  $("appView").classList.add("hidden");
  $("guestView").classList.remove("hidden");
  initGuestInviteMode(inviteCodeParam);
}

async function initGuestInviteMode(code) {
  $("guestNameInput").value = localStorage.getItem("ld_guest_name") || "ゲスト";
  let inviteData = null;
  let guestPc = null, guestCtrlDc = null, guestBgmDc = null;
  let guestUnsubs = [], guestSessionId = "", guestBgmOn = true, guestPointerOn = false, guestAllowControl = false;

  try {
    const snap = await getDoc(doc(db, "invites", code));
    if (!snap.exists()) {
      $("guestInviteSubtitle").textContent = "❌ 招待リンクが見つかりません";
      $("guestConnectBtn").disabled = true;
      return;
    }
    inviteData = snap.data();
    const invStatus = inviteData.status || (inviteData.active ? "active" : "revoked");
    const expired = inviteData.expiresAtMs && Date.now() > inviteData.expiresAtMs;
    if (invStatus === "paused" && !expired) {
      $("guestInviteSubtitle").textContent = "⏸ この招待リンクは現在「一時無効」です（ホスト側で再開されると視聴できます）";
      $("guestConnectBtn").disabled = true;
      return;
    }
    if (invStatus !== "active" || expired) {
      $("guestInviteSubtitle").textContent = "⛔ この招待リンクは期限切れまたは無効化されています";
      $("guestConnectBtn").disabled = true;
      return;
    }
    guestAllowControl = !!inviteData.allowControl;
    const expTime = inviteData.expiresAtMs ? new Date(inviteData.expiresAtMs).toLocaleTimeString("ja-JP", { hour: "2-digit", minute: "2-digit" }) : "--";
    const invNamePrefix = inviteData.name ? `🏷️ ${inviteData.name} ｜ ` : "";
    $("guestInviteSubtitle").textContent = `${invNamePrefix}接続先: ${inviteData.hostDeviceName || "スマホ"} ｜ ${guestAllowControl ? "🎮 操作OK" : "👀 見るだけ（ポインター可）"} ｜ ${expTime}まで有効`;
  } catch (e) {
    $("guestInviteSubtitle").textContent = "⚠️ 招待情報の読込に失敗（Firestoreの invites 公開ルールを確認してください）";
    $("guestJoinErr").textContent = e.message;
    $("guestConnectBtn").disabled = true;
    return;
  }

  function stopGuest(sendBye = true) {
    if (sendBye && guestSessionId) {
      try { if (guestCtrlDc?.readyState === "open") guestCtrlDc.send(JSON.stringify({ type: "bye" })); } catch {}
      addDoc(collection(db, "invites", code, "commands"), {
        type: "guest_leave", payload: { sessionId: guestSessionId }, status: "pending", createdAt: serverTimestamp()
      }).catch(() => {});
      guestSessionId = "";
    }
    guestUnsubs.forEach((f) => { try { f && f(); } catch {} }); guestUnsubs = [];
    if (guestCtrlDc) { try { guestCtrlDc.close(); } catch {} guestCtrlDc = null; }
    if (guestBgmDc) { try { guestBgmDc.close(); } catch {} guestBgmDc = null; }
    if (guestPc) { try { guestPc.close(); } catch {} guestPc = null; }
    $("guestVideo").srcObject = null; $("guestVideo").classList.add("hidden");
    $("guestPrivacyVeil").classList.add("hidden");
    $("guestPlaceholder").classList.remove("hidden");
    $("guestControlsBar").classList.add("hidden");
    $("guestJoinBox").classList.remove("hidden");
    $("guestHud").textContent = "⚪ 切断済み";
  }

  $("guestConnectBtn").onclick = async () => {
    unlockIosAudioInGesture();
    const gName = $("guestNameInput").value.trim() || "ゲスト";
    localStorage.setItem("ld_guest_name", gName);
    $("guestJoinErr").textContent = "";
    $("guestJoinBox").classList.add("hidden");
    $("guestControlsBar").classList.remove("hidden");
    $("guestHud").textContent = "🔄 接続中...";
    $("guestPlaceholder").textContent = "ホストスマホへ接続しています...";

    guestSessionId = "g_" + Date.now();
    const sRef = doc(db, "invites", code, "sessions", guestSessionId);
    const pc = new RTCPeerConnection({ iceServers: [{ urls: "stun:stun.l.google.com:19302" }, { urls: "stun:stun1.l.google.com:19302" }] });
    guestPc = pc;
    pc.addTransceiver("video", { direction: "recvonly" });

    guestCtrlDc = pc.createDataChannel("control", { ordered: true });
    guestCtrlDc.onopen = () => {
      guestCtrlDc.send(JSON.stringify({ type: "bgm_pref", enabled: guestBgmOn }));
    };
    guestCtrlDc.onmessage = (ev) => {
      try {
        const msg = JSON.parse(ev.data);
        if (msg.type === "host_kick") { showToast("⛔ " + (msg.reason || "終了しました")); stopGuest(false); }
        else if (msg.type === "host_remote_allowed") { guestAllowControl = !!msg.enabled; }
        else if (msg.type === "privacy_mode") { $("guestPrivacyVeil").classList.toggle("hidden", !msg.enabled); }
        else if (msg.type === "pointer") { showPointerOnStage($("guestVideo"), $("guestPointerDot"), $("guestPointerLabel"), msg.x, msg.y, msg.label); }
      } catch {}
    };

    guestBgmDc = pc.createDataChannel("bgm", { ordered: false, maxRetransmits: 0 });
    guestBgmDc.binaryType = "arraybuffer";
    guestBgmDc.onmessage = (ev) => {
      if (!guestBgmOn) return;
      if (ev.data instanceof ArrayBuffer) playBgmPcmChunk(ev.data);
      else if (ev.data instanceof Blob) ev.data.arrayBuffer().then(playBgmPcmChunk);
    };

    pc.ontrack = (ev) => {
      if (ev.track.kind === "video") {
        const gv = $("guestVideo");
        gv.srcObject = (ev.streams && ev.streams[0]) ? ev.streams[0] : new MediaStream([ev.track]);
        gv.classList.remove("hidden");
        $("guestPlaceholder").classList.add("hidden");
        $("guestHud").textContent = "🟢 視聴中";
        gv.play().catch(() => {});
      }
    };
    pc.onicecandidate = (ev) => {
      if (ev.candidate) {
        addDoc(collection(sRef, "viewerCandidates"), { sdpMid: ev.candidate.sdpMid, sdpMLineIndex: ev.candidate.sdpMLineIndex, candidate: ev.candidate.candidate }).catch(() => {});
      }
    };

    const offer = await pc.createOffer();
    await pc.setLocalDescription(offer);
    await setDoc(sRef, { offer: { type: offer.type, sdp: offer.sdp }, status: "offering", createdAt: serverTimestamp() });
    await addDoc(collection(db, "invites", code, "commands"), {
      type: "guest_join",
      payload: { sessionId: guestSessionId, viewerName: gName, wantBgm: guestBgmOn },
      status: "pending", createdAt: serverTimestamp()
    });

    guestUnsubs.push(onSnapshot(doc(db, "invites", code), (invSnap) => {
      if (!invSnap.exists()) {
        showToast("⛔ 招待リンクが削除・無効化されました");
        $("guestInviteSubtitle").textContent = "⛔ 招待リンクが削除・無効化されました";
        stopGuest(false);
        return;
      }
      const idata = invSnap.data();
      const st = idata.status || (idata.active ? "active" : "revoked");
      const exp = idata.expiresAtMs && Date.now() > idata.expiresAtMs;
      if (st !== "active" || exp) {
        const msg = st === "paused" ? "⏸ 招待リンクが一時無効にされました" : exp ? "⌛ 招待リンクの有効期限が切れました" : "⛔ 招待リンクが無効化されました";
        showToast(msg);
        $("guestInviteSubtitle").textContent = msg;
        stopGuest(false);
      }
    }));

    let applied = false;
    guestUnsubs.push(onSnapshot(sRef, async (snap) => {
      if (!snap.exists()) return;
      const d = snap.data();
      if (d.status === "ended_by_host") { showToast("⛔ ホスト側で終了しました"); stopGuest(false); return; }
      if (d.status === "screen_share_off") { $("guestHud").textContent = "⚪ ホストの画面共有がOFFです"; return; }
      if (d.status === "error") { $("guestHud").textContent = "🔴 エラー: " + (d.error || ""); return; }
      if (!applied && d.answer?.sdp) { applied = true; await pc.setRemoteDescription(new RTCSessionDescription(d.answer)); }
    }));
    guestUnsubs.push(onSnapshot(collection(sRef, "hostCandidates"), (snap) => {
      snap.docChanges().forEach((chg) => {
        if (chg.type === "added") {
          const c = chg.doc.data();
          pc.addIceCandidate(new RTCIceCandidate({ sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex, candidate: c.candidate })).catch(() => {});
        }
      });
    }));
  };

  $("guestBgmBtn").onclick = () => {
    unlockIosAudioInGesture();
    guestBgmOn = !guestBgmOn;
    $("guestBgmBtn").textContent = guestBgmOn ? "🔊 BGM:ON" : "🔇 BGM:OFF";
    if (guestCtrlDc?.readyState === "open") guestCtrlDc.send(JSON.stringify({ type: "bgm_pref", enabled: guestBgmOn }));
  };
  $("guestPointerBtn").onclick = () => {
    guestPointerOn = !guestPointerOn;
    $("guestPointerBtn").textContent = guestPointerOn ? "🔴 ポインターON" : "🔴 ポインター";
  };
  $("guestShotBtn").onclick = () => takeVideoScreenshot($("guestVideo"), "LinkerGuest");
  $("guestRecBtn").onclick = () => toggleVideoRecording($("guestVideo"), $("guestRecBtn"), "LinkerGuest");
  $("guestFsBtn").onclick = () => {
    const st = $("guestStage");
    if (!document.fullscreenElement) (st.requestFullscreen || st.webkitRequestFullscreen)?.call(st);
    else (document.exitFullscreen || document.webkitExitFullscreen)?.call(document);
  };
  $("guestLeaveBtn").onclick = () => stopGuest(true);

  const gv = $("guestVideo");
  let gd = null;
  gv.addEventListener("pointerdown", (e) => { gd = getVideoPointerRatio(gv, e); });
  gv.addEventListener("pointerup", (e) => {
    if (!gd || guestCtrlDc?.readyState !== "open") return;
    const gu = getVideoPointerRatio(gv, e);
    if (guestPointerOn || !guestAllowControl) {
      const lbl = $("guestNameInput").value.trim() || "ゲスト";
      showPointerOnStage(gv, $("guestPointerDot"), $("guestPointerLabel"), gu.x, gu.y, lbl);
      guestCtrlDc.send(JSON.stringify({ type: "pointer", x: gu.x, y: gu.y, label: lbl }));
    } else if (Math.hypot(gu.cx - gd.cx, gu.cy - gd.cy) < 14) {
      guestCtrlDc.send(JSON.stringify({ type: "tap", x: gu.x, y: gu.y }));
    } else {
      guestCtrlDc.send(JSON.stringify({ type: "swipe", x1: gd.x, y1: gd.y, x2: gu.x, y2: gu.y, duration: Math.min(900, Math.max(80, gu.t - gd.t)) }));
    }
    gd = null;
  });
  window.addEventListener("beforeunload", () => stopGuest(true));
}

// =========================================================================
// 通常ログイン＆メイン機能（招待リンクでない場合）
// =========================================================================
if (!inviteCodeParam) {
  getRedirectResult(auth).catch((e) => {
    if (e?.message) $("authError").textContent = "Googleログイン失敗: " + e.message;
  });

  $("googleLoginBtn").onclick = async () => {
    $("authError").textContent = "";
    try { await signInWithPopup(auth, googleProvider); }
    catch (e) {
      const c = e?.code || "";
      if (["auth/popup-blocked", "auth/popup-closed-by-user", "auth/cancelled-popup-request", "auth/operation-not-supported-in-this-environment"].includes(c)) {
        $("authError").textContent = "別画面でGoogleログインを開きます...";
        try { await signInWithRedirect(auth, googleProvider); return; }
        catch (re) { $("authError").textContent = "Googleログイン失敗: " + (re.message || re); return; }
      }
      $("authError").textContent = "Googleログイン失敗: " + (e.message || e);
    }
  };
  $("loginBtn").onclick = async () => {
    $("authError").textContent = "";
    try { await signInWithEmailAndPassword(auth, $("emailInput").value.trim(), $("passInput").value); }
    catch (e) { $("authError").textContent = "ログイン失敗: " + e.message; }
  };
  $("signupBtn").onclick = async () => {
    $("authError").textContent = "";
    try { await createUserWithEmailAndPassword(auth, $("emailInput").value.trim(), $("passInput").value); }
    catch (e) { $("authError").textContent = "登録失敗: " + e.message; }
  };

  onAuthStateChanged(auth, async (user) => {
    clearAllUnsubs();
    currentUser = user;
    unlockedDeviceId = null; unlockedPassHash = "";
    if (!user) {
      $("authView").classList.remove("hidden");
      $("appView").classList.add("hidden");
      return;
    }
    $("authView").classList.add("hidden");
    $("appView").classList.remove("hidden");
    $("userEmailLabel").textContent = user.email || user.uid;
    $("settingsEmail").textContent = user.email || "(なし)";
    $("settingsUid").textContent = user.uid;
    $("webNicknameInput").value = localStorage.getItem("ld_web_nickname") || "";
    await detectDetailedDevice();
    updateGateVsWorkspace();
    applyAdminModeUi();
    publishWebSession(true);
    sessionHbTimer = setInterval(() => publishWebSession(true), 25000);
    subscribeBase(user.uid);
    checkLatestRelease();
  });
}

function publishWebSession(online = true) {
  if (!currentUser) return;
  const activeDev = getActiveDevice();
  const detailed = detectedModelInfo.detailedName || detectedModelInfo.model;
  setDoc(doc(db, "users", currentUser.uid, "sessions", webSessionId), {
    displayName: getMyDisplayName(),
    nickname: getMySavedNickname(),
    detailedName: detailed,
    model: detailed,
    deviceType: detectedModelInfo.deviceType || "pc",
    platform: "web",
    os: detectedModelInfo.os,
    nicknameUpdatedAt: getMyNicknameUpdatedAt(),
    online,
    activeTarget: activeDev ? (activeDev.name || activeDev.model || "") : "",
    lastSeen: serverTimestamp()
  }, { merge: true }).catch(() => {});
}

async function renameTargetNickname({ sessionId = "", deviceId = "", currentNickname = "", detailedName = "" }) {
  if (!currentUser) return;
  const baseDetail = (detailedName || "端末").trim();
  const ans = prompt(`「${baseDetail}」のあだ名を入力してください\n（空欄でOKを押すとあだ名を解除します）`, currentNickname || "");
  if (ans === null) return;
  const newNick = ans.trim();
  const now = Date.now();
  const newDisp = (newNick && newNick.toLowerCase() !== baseDetail.toLowerCase()) ? `${newNick} (${baseDetail})` : baseDetail;

  if (sessionId === webSessionId) {
    setMyLocalNickname(newNick, now);
  }
  const tasks = [];
  if (sessionId) {
    tasks.push(setDoc(doc(db, "users", currentUser.uid, "sessions", sessionId), {
      nickname: newNick,
      displayName: newDisp,
      detailedName: baseDetail,
      nicknameUpdatedAt: now
    }, { merge: true }));
  }
  const resolvedDevId = deviceId || (sessionId.startsWith("and_") ? sessionId.slice(4) : "");
  if (resolvedDevId) {
    tasks.push(setDoc(doc(db, "users", currentUser.uid, "devices", resolvedDevId), {
      nickname: newNick,
      name: newDisp,
      detailedName: baseDetail,
      nicknameUpdatedAt: now
    }, { merge: true }));
  }
  try {
    await Promise.all(tasks);
    showToast(newNick ? `🏷️ あだ名を「${newNick}」に保存しました` : `🏷️ あだ名を解除しました（${baseDetail}）`);
  } catch (e) {
    showToast("❌ あだ名保存失敗: " + e.message);
  }
}

function openWebNicknameEditor() {
  if (!$("webNicknameEditorRow")) return;
  $("webNicknameInput").value = getMySavedNickname();
  $("webNicknameEditorRow").classList.remove("hidden");
  $("webNicknameEditBtn")?.classList.add("hidden");
  setTimeout(() => { $("webNicknameInput")?.focus(); $("webNicknameInput")?.select(); }, 20);
}
function closeWebNicknameEditor() {
  $("webNicknameEditorRow")?.classList.add("hidden");
  $("webNicknameEditBtn")?.classList.remove("hidden");
}
function saveWebNicknameFromEditor() {
  const nick = $("webNicknameInput").value.trim();
  setMyLocalNickname(nick, Date.now());
  publishWebSession(true);
  closeWebNicknameEditor();
  showToast(nick ? `🏷️ あだ名を「${nick}」に保存しました` : `🏷️ あだ名を解除しました（${detectedModelInfo.detailedName || detectedModelInfo.model}）`);
}
if ($("webNicknameEditBtn")) $("webNicknameEditBtn").onclick = openWebNicknameEditor;
if ($("webNicknameCancelBtn")) $("webNicknameCancelBtn").onclick = closeWebNicknameEditor;
$("webNicknameSaveBtn").onclick = saveWebNicknameFromEditor;
$("webNicknameInput").addEventListener("keydown", (e) => {
  if (e.key === "Enter") { e.preventDefault(); saveWebNicknameFromEditor(); }
  else if (e.key === "Escape") { closeWebNicknameEditor(); }
});

function clearAllUnsubs() {
  if (sessionHbTimer) { clearInterval(sessionHbTimer); sessionHbTimer = null; }
  unsubs.forEach((f) => { try { f && f(); } catch {} }); unsubs = [];
  deviceUnsubs.forEach((f) => { try { f && f(); } catch {} }); deviceUnsubs = [];
  stopRtcSession(true, true);
}
const doLogout = async () => {
  publishWebSession(false);
  clearAllUnsubs();
  unlockedDeviceId = null; unlockedPassHash = ""; setAdminMode(false, true);
  await signOut(auth);
  showToast("ログアウトしました");
};
$("logoutTopBtn").onclick = doLogout;
$("switchAccountBtn").onclick = doLogout;

// ===== スマホ毎設定永続化 =====
function devPrefKey(devId) { return "ld_dev_prefs_v1_" + devId; }
function loadWebDevicePrefs(devId) {
  if (!devId) return;
  try {
    const raw = localStorage.getItem(devPrefKey(devId));
    const p = raw ? JSON.parse(raw) : {};
    $("rtcViewOnly").value = p.rtcViewOnly || "control";
    $("rtcPriority").value = p.rtcPriority || "smooth";
    $("rtcRes").value = String(p.rtcRes || "720");
    $("rtcFps").value = String(p.rtcFps || "60");
    $("camFacingSelect").value = p.camFacing || "back";
    $("camFlashCheck").checked = !!p.camFlash;
    $("recSecSelect").value = String(p.recSec || "5");
    webViewOnly = ($("rtcViewOnly").value === "view");
    webBgmOn = (p.webBgmOn !== undefined) ? !!p.webBgmOn : true;
    webMicOn = !!p.webMicOn;
    webCamOn = !!p.webCamOn;
    webCamFacing = p.webCamFacing || "user";
    liveCamFacing = p.camFacing || "back";
    refreshWebCallUi();
    const targetTab = (p.lastTab && $("tab-" + p.lastTab)) ? p.lastTab : "dashboard";
    document.querySelectorAll(".tab-btn").forEach((b) => b.classList.toggle("active", b.dataset.tab === targetTab));
    document.querySelectorAll(".tab-panel").forEach((el) => el.classList.toggle("hidden", el.id !== "tab-" + targetTab));
  } catch {}
}
function saveWebDevicePrefs(devId = unlockedDeviceId) {
  if (!devId) return;
  try {
    const activeTabBtn = document.querySelector(".tab-btn.active");
    localStorage.setItem(devPrefKey(devId), JSON.stringify({
      rtcViewOnly: $("rtcViewOnly").value || "control",
      rtcPriority: $("rtcPriority").value || "smooth",
      rtcRes: $("rtcRes").value || "720",
      rtcFps: $("rtcFps").value || "60",
      webBgmOn, webMicOn, webCamOn, webCamFacing,
      camFacing: $("camFacingSelect").value || liveCamFacing || "back",
      camFlash: !!$("camFlashCheck").checked,
      recSec: $("recSecSelect").value || "5",
      lastTab: activeTabBtn?.dataset?.tab || "dashboard"
    }));
  } catch {}
}

function logAccessToDevice(deviceId, action, status = "start", extra = {}) {
  if (!currentUser || !deviceId) return;
  addDoc(collection(db, "users", currentUser.uid, "devices", deviceId, "access_logs"), {
    viewerName: getMyViewerName(),
    action, status, ...extra, createdAt: serverTimestamp()
  }).catch(() => {});
}
function logAdminAuthResult(ok) {
  if (!currentUser) return;
  const targets = unlockedDeviceId ? [unlockedDeviceId] : devices.map((d) => d.id);
  targets.forEach((id) => {
    logAccessToDevice(id, ok ? "🛡️ 管理者パスワード認証 成功" : "🛡️ 管理者パスワード認証 失敗", ok ? "auth_success" : "auth_failed", { authType: "admin", authSuccess: !!ok });
  });
}

function updateGateVsWorkspace() {
  const d = getActiveDevice();
  $("deviceGateCard").classList.toggle("hidden", !!d);
  $("workspaceView").classList.toggle("hidden", !d);
  if (d) {
    $("activeDeviceTitle").textContent = `${isOnline(d) ? "🟢" : "⚪"} ${d.name || d.model}`;
    $("activeDeviceSub").textContent = `🔋 ${d.battery ?? "--"}% ・ ${d.accessPassEnabled ? "🔒パス保護ON" : "🔓パスなし"} ・ v${d.appVersion || "1.8.1"}`;
  }
}

function lockWorkspace(reason) {
  const prevId = unlockedDeviceId;
  if (prevId) logAccessToDevice(prevId, "🔒 アクセス終了", "end");
  stopRtcSession(true, true);
  stopWebLocalTracks();
  deviceUnsubs.forEach((f) => { try { f && f(); } catch {} }); deviceUnsubs = [];
  unlockedDeviceId = null; unlockedPassHash = "";
  publishWebSession(true);
  updateGateVsWorkspace();
  if (reason) showToast(reason);
}
$("switchDeviceBtn").onclick = () => lockWorkspace("機種選択画面に戻りました");

function renderDeviceGate() {
  const box = $("deviceGateList");
  box.innerHTML = "";
  $("noDeviceGateMsg").classList.toggle("hidden", devices.length > 0);
  devices.forEach((d) => {
    const card = document.createElement("div");
    card.className = "device-card";
    const typeIcon = getDeviceTypeIcon(d.deviceType, "android");
    const detailed = d.detailedName || d.model || d.name || d.id;
    const savedNick = (d.nickname && d.nickname !== d.model && d.nickname !== detailed) ? d.nickname : "";
    const titleText = savedNick || d.name || detailed;
    const subDetailLine = `<div class="muted" style="font-size:0.75rem;margin-top:3px">${typeIcon} ${escapeHtml(detailed)}${d.androidVersion ? ` ・ Android ${escapeHtml(d.androidVersion)}` : ""}</div>`;
    const lockBadge = d.accessPassEnabled ? `<span class="badge" style="color:var(--warn)">🔒 パスワード保護</span>` : `<span class="badge">🔓 パスなし</span>`;
    const shareBadge = d.screenSharing ? `<span class="badge" style="color:var(--success)">🖥️ 共有ON</span>` : "";
    const viewBadge = d.isBeingViewed ? `<span class="badge" style="color:var(--danger)">🔴 ${d.activeViewerCount > 1 ? d.activeViewerCount + "人閲覧中" : "アクセス中"}</span>` : "";
    const appLine = d.currentAppName ? `<div class="muted" style="font-size:0.76rem;margin-top:4px">📱 表示中: ${escapeHtml(d.currentAppName)}</div>` : "";
    const delBtnHtml = adminModeOn ? `<button class="sm danger del-gate-dev">🗑️ 削除</button>` : "";
    card.innerHTML = `
      <div class="row" style="justify-content:space-between;align-items:flex-start">
        <div style="font-weight:800;font-size:1rem"><span class="dot ${isOnline(d) ? "online" : ""}"></span>${escapeHtml(titleText)}</div>
        <button class="sm rename-gate-dev" title="あだ名を変更">✏️ あだ名</button>
      </div>
      ${subDetailLine}
      <div class="muted mt">🔋 ${d.battery ?? "--"}% ・ v${escapeHtml(d.appVersion || "1.0")} ・ ${isOnline(d) ? "オンライン" : "オフライン"}</div>
      ${appLine}
      <div class="row mt" style="justify-content:space-between"><div class="row">${lockBadge}${shareBadge}${viewBadge}</div>${delBtnHtml}</div>
    `;
    const renBtn = card.querySelector(".rename-gate-dev");
    if (renBtn) {
      renBtn.onclick = (ev) => {
        ev.stopPropagation();
        renameTargetNickname({
          sessionId: "and_" + d.id,
          deviceId: d.id,
          currentNickname: savedNick,
          detailedName: detailed
        });
      };
    }
    const delBtn = card.querySelector(".del-gate-dev");
    if (delBtn) {
      delBtn.onclick = (ev) => {
        ev.stopPropagation();
        deleteDeviceAdmin(d.id, d.name || d.model || d.id);
      };
    }
    card.onclick = () => attemptUnlockDevice(d);
    box.appendChild(card);
  });
}

function renderSessionsLists() {
  const renderInto = (el, withKick) => {
    if (!el) return;
    el.innerHTML = "";
    if (!allSessions.length) { el.innerHTML = `<div class="muted">セッション情報なし</div>`; return; }
    allSessions.forEach((s) => {
      const on = isSessionOnline(s);
      const isMe = (s.id === webSessionId);
      const typeIcon = getDeviceTypeIcon(s.deviceType, s.platform);
      const kind = s.platform === "android" ? `${typeIcon}アプリ` : `${typeIcon}Web`;
      const detailed = s.detailedName || s.model || s.displayName || s.id;
      const savedNick = (s.nickname || "").trim();
      const titleName = savedNick || s.displayName || detailed;
      const time = s.lastSeen?.toDate ? s.lastSeen.toDate().toLocaleString("ja-JP", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit" }) : "--";
      const tgt = s.activeTarget ? ` → ${escapeHtml(s.activeTarget)}` : "";
      const detailSub = [
        (savedNick || titleName !== detailed) ? detailed : "",
        s.os || "",
        time
      ].filter(Boolean).map(escapeHtml).join(" ・ ");
      const div = document.createElement("div");
      div.className = "item";
      div.style.padding = "8px 10px";
      const adminBtns = (withKick && !isMe)
        ? `<button class="sm danger kick-sess-btn">🚪 強制ログアウト</button><button class="sm del-sess-btn" style="background:#b91c1c;color:#fff;border:none">🗑️ 削除</button>`
        : "";
      div.innerHTML = `<div class="row" style="justify-content:space-between"><div><strong>${on ? "🟢" : "⚪"} ${kind} ${escapeHtml(titleName)}${isMe ? " (自分)" : ""}</strong><div class="muted" style="font-size:0.74rem">${detailSub}${tgt}</div></div><div class="row"><button class="sm rename-sess-btn">✏️ あだ名</button>${adminBtns}</div></div>`;
      div.querySelector(".rename-sess-btn").onclick = () => {
        renameTargetNickname({
          sessionId: s.id,
          deviceId: s.id.startsWith("and_") ? s.id.slice(4) : "",
          currentNickname: savedNick,
          detailedName: detailed
        });
      };
      if (withKick && !isMe) {
        div.querySelector(".kick-sess-btn").onclick = async () => {
          if (!confirm(`「${s.displayName || s.model}」を強制ログアウトさせますか？`)) return;
          await setDoc(doc(db, "users", currentUser.uid, "sessions", s.id), { forceLogout: true, online: false }, { merge: true });
          showToast("🚪 強制ログアウトを送信しました");
        };
        div.querySelector(".del-sess-btn").onclick = () => deleteSessionAdmin(s.id, s.displayName || s.model || s.id);
      }
      el.appendChild(div);
    });
  };
  renderInto($("gateSessionsList"), adminModeOn);
  renderInto($("settingsSessionsList"), adminModeOn);
}

function attemptUnlockDevice(d) {
  if (d.accessPassEnabled) {
    pendingGateDevice = d;
    $("passModalTitle").textContent = `🔒 パスワード認証 (${d.name || d.model})`;
    $("passModalInput").value = "";
    $("passModalErr").textContent = "";
    $("passModal").classList.remove("hidden");
    setTimeout(() => $("passModalInput").focus(), 50);
  } else {
    logAccessToDevice(d.id, "🔓 端末へアクセス (パス保護OFF)", "start", { authType: "none" });
    openDeviceWorkspace(d, "");
  }
}

$("passModalCancel").onclick = () => { $("passModal").classList.add("hidden"); pendingGateDevice = null; };
$("passModalOk").onclick = async () => {
  if (!pendingGateDevice) return;
  const h = await hashAccessPass($("passModalInput").value.trim());
  const expected = sharedAccessPassHash || pendingGateDevice.accessPassHash || await hashAccessPass(DEFAULT_ACCESS_PASS);
  if (h === expected) {
    const target = pendingGateDevice;
    pendingGateDevice = null;
    $("passModal").classList.add("hidden");
    logAccessToDevice(target.id, "🔓 アクセスパスワード認証 成功", "auth_success", { authType: "access", authSuccess: true });
    openDeviceWorkspace(target, h);
    showToast("🔓 認証しました！");
  } else {
    logAccessToDevice(pendingGateDevice.id, "🔒 アクセスパスワード認証 失敗", "auth_failed", { authType: "access", authSuccess: false });
    $("passModalErr").textContent = "❌ パスワードが違います";
  }
};
$("passModalInput").onkeydown = (e) => { if (e.key === "Enter") $("passModalOk").click(); };

function openDeviceWorkspace(d, passHash) {
  unlockedDeviceId = d.id;
  unlockedPassHash = passHash;
  loadWebDevicePrefs(d.id);
  publishWebSession(true);
  subscribeSelectedDevice(currentUser.uid, d.id);
  updateGateVsWorkspace();
  renderDashboard();
}

// ===== ワンタイム招待リンク（時計入力・権限選択・一時無効/再開/無効・履歴＆管理者削除） =====
function formatUntilDefaultTime() {
  const dt = new Date(Date.now() + 30 * 60 * 1000);
  return `${String(dt.getHours()).padStart(2, "0")}:${String(dt.getMinutes()).padStart(2, "0")}`;
}
$("webInvTimeModeSelect").onchange = () => {
  const mode = $("webInvTimeModeSelect").value;
  if (mode === "until") {
    $("webInvTimeLabel").textContent = "🕒 終了時刻 (HH:MM):";
    $("webInvTimeInput").value = formatUntilDefaultTime();
  } else {
    $("webInvTimeLabel").textContent = "⏱️ 有効時間 (HH:MM):";
    $("webInvTimeInput").value = "00:30";
  }
};

$("webInviteIssueBtn").onclick = async () => {
  const d = getActiveDevice();
  if (!currentUser || !d) return showToast("端末を選択してください");

  const allowControl = ($("webInvPermSelect").value === "control");
  const timeMode = $("webInvTimeModeSelect").value;
  const rawTime = ($("webInvTimeInput").value || "00:30").split(":");
  const hh = Number(rawTime[0] || 0);
  const mm = Number(rawTime[1] || 0);

  const nowMs = Date.now();
  let expiresAtMs = nowMs + 30 * 60 * 1000;
  let durationLabel = "30分間";

  if (timeMode === "duration") {
    const totalMin = Math.max(1, hh * 60 + mm);
    expiresAtMs = nowMs + totalMin * 60 * 1000;
    durationLabel = hh > 0 ? `${hh}時間${mm}分間` : `${totalMin}分間`;
  } else {
    const dt = new Date();
    dt.setHours(hh, mm, 0, 0);
    if (dt.getTime() <= nowMs) dt.setDate(dt.getDate() + 1);
    expiresAtMs = dt.getTime();
    durationLabel = `${dt.toLocaleString("ja-JP", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit" })}まで`;
  }

  const inviteName = ($("webInvNameInput")?.value || "").trim().slice(0, 40);
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  let code = "";
  for (let i = 0; i < 8; i++) code += chars[Math.floor(Math.random() * chars.length)];
  try {
    await setDoc(doc(db, "invites", code), {
      hostUid: currentUser.uid,
      hostDeviceId: d.id,
      hostDeviceName: d.name || d.model || "Android",
      name: inviteName,
      allowControl,
      status: "active",
      active: true,
      timeMode,
      durationLabel,
      expiresAtMs,
      createdAtMs: nowMs,
      createdAt: serverTimestamp()
    });
    if ($("webInvNameInput")) $("webInvNameInput").value = "";
    const url = `${location.origin}${location.pathname}?invite=${code}`;
    navigator.clipboard?.writeText(url).catch(() => {});
    showToast(inviteName ? `🎫「${inviteName}」を発行＆コピーしました！（${durationLabel}）` : `🎫 招待リンクを発行＆コピーしました！（${durationLabel}）`);
  } catch (e) {
    showToast("招待発行失敗（Firestoreルール確認）: " + e.message);
  }
};

async function setInviteStatusWeb(code, newStatus) {
  const isActive = (newStatus === "active");
  try {
    await setDoc(doc(db, "invites", code), { status: newStatus, active: isActive, updatedAt: serverTimestamp() }, { merge: true });
    showToast(newStatus === "paused" ? "⏸ 一時無効にしました（接続中ゲスト切断）" : newStatus === "active" ? "▶ 招待リンクを再開しました" : "⛔ 完全無効にしました（接続中ゲスト切断）");
  } catch (e) { showToast("変更失敗: " + e.message); }
}

async function renameInviteWeb(code, currentName = "") {
  if (!currentUser) return;
  const input = prompt(`招待リンク (${code}) の名前を入力（空欄で名前なし・最大40文字）:`, currentName || "");
  if (input === null) return;
  const nextName = input.trim().slice(0, 40);
  try {
    await setDoc(doc(db, "invites", code), { name: nextName, updatedAt: serverTimestamp() }, { merge: true });
    showToast(nextName ? `🏷️ 名前を「${nextName}」に変更しました` : "🏷️ 名前をクリアしました");
  } catch (e) { showToast("名前変更失敗: " + e.message); }
}

async function deleteInviteAdminWeb(code, name = "") {
  if (!adminModeOn || !currentUser) return showToast("削除は管理者モードON時のみ可能です");
  const disp = name ? `「${name}」(${code})` : `招待コード ${code}`;
  if (!confirm(`${disp} を削除しますか？\n削除するとリンクは強制無効化され、接続中のゲストも即切断されます。`)) return;
  try {
    await deleteDoc(doc(db, "invites", code));
    showToast(`🗑️ ${disp} を削除・強制無効化しました`);
  } catch (e) { showToast("削除失敗: " + e.message); }
}

$("webInvClearAllAdminBtn").onclick = async () => {
  if (!adminModeOn || !currentUser || !myInvites.length) return;
  if (!confirm(`発行済み招待リンク (${myInvites.length}件) を一括削除し、すべて強制無効化しますか？`)) return;
  for (const inv of myInvites) {
    await deleteDoc(doc(db, "invites", inv.code)).catch(() => {});
  }
  showToast("🗑️ 招待履歴を一括削除・強制無効化しました");
};

function renderWebInviteHistory() {
  const list = $("webInviteHistoryList");
  if (!list) return;
  list.innerHTML = "";
  if (!myInvites.length) {
    list.innerHTML = `<div class="muted">発行済みの招待リンクはまだありません</div>`;
    return;
  }
  const now = Date.now();
  myInvites.forEach((inv) => {
    const expired = inv.expiresAtMs && inv.expiresAtMs <= now;
    const status = inv.status || (inv.active ? "active" : "revoked");
    const statusLabel = status === "revoked" ? "⛔ 無効" : expired ? "⌛ 期限切れ" : status === "paused" ? "⏸ 一時無効" : "🟢 有効";
    const statusColor = (status === "active" && !expired) ? "var(--success)" : (status === "paused" && !expired) ? "var(--warn)" : "var(--muted)";
    const expStr = inv.expiresAtMs ? new Date(inv.expiresAtMs).toLocaleString("ja-JP", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit" }) : "--";
    const url = `${location.origin}${location.pathname}?invite=${inv.code}`;

    const div = document.createElement("div");
    div.className = "item";
    div.style.padding = "9px 11px";
    const nameLine = inv.name ? `<div style="font-weight:800;font-size:0.9rem;margin-bottom:3px">🏷️ ${escapeHtml(inv.name)}</div>` : "";
    div.innerHTML = `
      ${nameLine}
      <div class="item-meta"><strong style="color:${statusColor}">${statusLabel} ｜ ${escapeHtml(inv.code)} (${inv.allowControl ? "🎮操作OK" : "👀見る専"})</strong><span>期限: ${expStr}</span></div>
      <div class="muted" style="font-size:0.75rem">${escapeHtml(inv.hostDeviceName || "")} ・ ${escapeHtml(inv.durationLabel || "")}</div>
      <div class="row mt inv-btn-row"></div>
    `;
    const row = div.querySelector(".inv-btn-row");
    if (!expired && status === "active") {
      const bCopy = document.createElement("button"); bCopy.className = "sm primary"; bCopy.textContent = "📋 コピー";
      bCopy.onclick = () => { navigator.clipboard?.writeText(url); showToast("📋 コピーしました"); };
      const bPause = document.createElement("button"); bPause.className = "sm warn"; bPause.textContent = "⏸ 一時無効";
      bPause.onclick = () => setInviteStatusWeb(inv.code, "paused");
      const bRev = document.createElement("button"); bRev.className = "sm"; bRev.textContent = "⛔ 無効";
      bRev.onclick = () => setInviteStatusWeb(inv.code, "revoked");
      row.append(bCopy, bPause, bRev);
    } else if (!expired && status === "paused") {
      const bRes = document.createElement("button"); bRes.className = "sm success"; bRes.textContent = "▶ 再開";
      bRes.onclick = () => setInviteStatusWeb(inv.code, "active");
      const bRev = document.createElement("button"); bRev.className = "sm"; bRev.textContent = "⛔ 完全無効";
      bRev.onclick = () => setInviteStatusWeb(inv.code, "revoked");
      row.append(bRes, bRev);
    }
    const bRename = document.createElement("button"); bRename.className = "sm"; bRename.textContent = "✏️ 名前";
    bRename.onclick = () => renameInviteWeb(inv.code, inv.name || "");
    row.append(bRename);
    if (adminModeOn) {
      const bDel = document.createElement("button"); bDel.className = "sm danger"; bDel.textContent = "🗑️ 削除";
      bDel.onclick = () => deleteInviteAdminWeb(inv.code, inv.name || "");
      row.append(bDel);
    }
    if (!row.childElementCount) row.remove();
    list.appendChild(div);
  });
}

// ===== 継続式 管理者モード =====
function setAdminMode(enabled, silent = false) {
  adminModeOn = !!enabled;
  localStorage.setItem("ld_admin_mode_on", adminModeOn ? "1" : "0");
  if (!adminModeOn) {
    if ($("adminNewAccessPassInput")) $("adminNewAccessPassInput").value = "";
    if ($("adminNewPassInput")) $("adminNewPassInput").value = "";
  } else {
    fillAdminFields();
  }
  applyAdminModeUi();
  if (!silent) showToast(adminModeOn ? "🛡️ 管理者モードをONにしました（OFFにするまで継続）" : "🔒 管理者モードをOFFにしました");
}

function applyAdminModeUi() {
  const on = !!currentUser && adminModeOn;
  $("adminModeBar").classList.toggle("hidden", !on);
  $("inlineAdminCard").classList.toggle("hidden", !on);
  $("openAdminBtn").textContent = on ? "🛡️ 管理者:ON" : "🛡️ 管理者:OFF";
  $("openAdminBtn").style.background = on ? "#e11d48" : "#4c1d95";
  $("historyAdminLockBadge").classList.toggle("hidden", on);
  $("historyAdminActions").classList.toggle("hidden", !on);
  $("webInvDelLockBadge").classList.toggle("hidden", on);
  $("webInvClearAllAdminBtn").classList.toggle("hidden", !on);
  renderWebInviteHistory();
  if (on) fillAdminFields();
  renderDeviceGate();
  renderAdminDevices();
  renderSessionsLists();
}

$("openAdminBtn").onclick = () => {
  if (adminModeOn) { setAdminMode(false); return; }
  $("adminAuthErr").textContent = "";
  $("adminPassInput").value = "";
  $("adminPassModal").classList.remove("hidden");
  setTimeout(() => $("adminPassInput").focus(), 50);
};
$("adminPassCloseBtn").onclick = () => $("adminPassModal").classList.add("hidden");
$("adminModeBarOffBtn").onclick = () => setAdminMode(false);
$("adminTurnOffBtn").onclick = () => setAdminMode(false);

$("adminUnlockBtn").onclick = async () => {
  $("adminAuthErr").textContent = "";
  try {
    if (currentUser) {
      const snap = await getDoc(doc(db, "users", currentUser.uid, "settings", "security"));
      if (snap.exists()) {
        const s = snap.data();
        if (s.adminPassHash) sharedAdminPassHash = s.adminPassHash;
        if (s.accessPassHash) sharedAccessPassHash = s.accessPassHash;
        if (s.notice !== undefined) sharedNotice = s.notice;
        if (s.latestVersion) sharedLatestVersion = s.latestVersion;
      }
    }
  } catch {}
  const expected = sharedAdminPassHash || systemConfigCache.adminPassHash || await hashAdminPass(DEFAULT_ADMIN_PASS);
  const entered = await hashAdminPass($("adminPassInput").value.trim());
  if (entered === expected) {
    logAdminAuthResult(true);
    $("adminPassInput").value = "";
    $("adminPassModal").classList.add("hidden");
    setAdminMode(true);
  } else {
    logAdminAuthResult(false);
    $("adminAuthErr").textContent = "❌ 管理者パスワードが違います";
  }
};
$("adminPassInput").onkeydown = (e) => { if (e.key === "Enter") $("adminUnlockBtn").click(); };

function fillAdminFields() {
  if (document.activeElement !== $("adminNoticeInput")) $("adminNoticeInput").value = sharedNotice || systemConfigCache.notice || "";
  if (document.activeElement !== $("adminVersionInput")) $("adminVersionInput").value = sharedLatestVersion || systemConfigCache.latestVersion || "1.8.1";
  renderAdminDevices();
}

async function clearDeviceAccessLogsAdmin(deviceId, label) {
  if (!adminModeOn || !currentUser) return showToast("管理者モードをONにしてください");
  if (!confirm(`「${label}」のアクセス履歴をすべて消去しますか？`)) return;
  const s = await getDocs(collection(db, "users", currentUser.uid, "devices", deviceId, "access_logs"));
  for (const docSnap of s.docs) await deleteDoc(docSnap.ref);
  showToast(`✅ ${label} のアクセス履歴を消去しました`);
}

async function clearAllDevicesLogsAdmin() {
  if (!adminModeOn || !currentUser || !devices.length) return;
  if (!confirm(`全端末 (${devices.length}台) のアクセス履歴をすべて消去しますか？`)) return;
  for (const d of devices) {
    const s = await getDocs(collection(db, "users", currentUser.uid, "devices", d.id, "access_logs"));
    for (const docSnap of s.docs) await deleteDoc(docSnap.ref);
  }
  showToast("✅ 全端末のアクセス履歴を消去しました");
}

async function deleteSessionAdmin(sessId, label) {
  if (!adminModeOn || !currentUser) return showToast("管理者モードをONにしてください");
  if (!confirm(`セッション「${label}」を一覧から削除しますか？\n※ 稼働中の場合は一度ログアウトしてから削除してください（再ログインすると自動再追加されます）。`)) return;
  try {
    await deleteDoc(doc(db, "users", currentUser.uid, "sessions", sessId));
    showToast(`🗑️ セッション「${label}」を削除しました`);
  } catch (e) {
    showToast("❌ セッション削除失敗: " + e.message);
  }
}

async function deleteDeviceAdmin(deviceId, label) {
  if (!adminModeOn || !currentUser) return showToast("管理者モードをONにしてください");
  if (!confirm(`端末「${label}」を削除しますか？\n\n・オンライン中の場合、その端末は自動でログアウトされます。\n・再度ログインすると自動で一覧に追加されます。\n・アクセス履歴などの関連データも削除されます。`)) return;
  const uid = currentUser.uid;
  const wasUnlocked = (unlockedDeviceId === deviceId);
  try {
    await setDoc(
      doc(db, "users", uid, "sessions", "and_" + deviceId),
      { forceLogout: true, deletedDevice: true, online: false },
      { merge: true }
    ).catch(() => {});
    await new Promise((r) => setTimeout(r, 400));

    for (const sub of ["access_logs", "commands", "meta", "webrtc"]) {
      try {
        const s = await getDocs(collection(db, "users", uid, "devices", deviceId, sub));
        for (const docSnap of s.docs) await deleteDoc(docSnap.ref).catch(() => {});
      } catch {}
    }

    await deleteDoc(doc(db, "users", uid, "devices", deviceId));

    if (wasUnlocked) {
      stopRtcSession(true, true);
      stopWebLocalTracks();
      deviceUnsubs.forEach((f) => { try { f && f(); } catch {} }); deviceUnsubs = [];
      unlockedDeviceId = null; unlockedPassHash = "";
      publishWebSession(true);
      updateGateVsWorkspace();
    }
    showToast(`🗑️ 端末「${label}」を削除しました`);
  } catch (e) {
    showToast("❌ 端末削除失敗: " + e.message);
  }
}

function renderAdminDevices() {
  const box = $("adminDeviceList");
  if (!box) return;
  box.innerHTML = "";
  devices.forEach((d) => {
    const div = document.createElement("div");
    div.className = "item";
    div.innerHTML = `<div class="row" style="justify-content:space-between"><div><strong>${escapeHtml(d.name || d.id)}</strong><div class="muted">${isOnline(d) ? "🟢オンライン" : "⚪オフライン"} / 🔋${d.battery ?? "--"}% / ${d.accessPassEnabled ? "🔒パスON" : "🔓パスOFF"} / v${escapeHtml(d.appVersion || "1.0")}</div></div><div class="row"><button class="sm del-dev-logs">🗑️ 履歴消去</button><button class="sm danger del-dev">🗑️ 端末削除</button></div></div>`;
    div.querySelector(".del-dev-logs").onclick = () => clearDeviceAccessLogsAdmin(d.id, d.name || d.id);
    div.querySelector(".del-dev").onclick = () => deleteDeviceAdmin(d.id, d.name || d.id);
    box.appendChild(div);
  });
}

$("adminClearAllLogsBtn").onclick = clearAllDevicesLogsAdmin;
$("historyClearAllBtn").onclick = clearAllDevicesLogsAdmin;
$("historyClearThisBtn").onclick = () => {
  const d = getActiveDevice();
  if (d) clearDeviceAccessLogsAdmin(d.id, d.name || d.id);
};

$("adminSaveBtn").onclick = async () => {
  if (!currentUser || !adminModeOn) return showToast("管理者モードをONにしてください");
  try {
    const noticeVal = $("adminNoticeInput").value.trim();
    const verVal = $("adminVersionInput").value.trim() || "1.8.1";
    const secPayload = { notice: noticeVal, latestVersion: verVal, updatedAt: serverTimestamp() };
    const np = $("adminNewPassInput").value.trim();
    if (np) { secPayload.adminPassHash = await hashAdminPass(np); sharedAdminPassHash = secPayload.adminPassHash; }
    const nap = $("adminNewAccessPassInput").value.trim();
    if (nap) { secPayload.accessPassHash = await hashAccessPass(nap); sharedAccessPassHash = secPayload.accessPassHash; }
    await setDoc(doc(db, "users", currentUser.uid, "settings", "security"), secPayload, { merge: true });
    sharedNotice = noticeVal; sharedLatestVersion = verVal;
    $("announceBanner").classList.toggle("hidden", !sharedNotice);
    $("announceText").textContent = sharedNotice;
    $("adminNewAccessPassInput").value = ""; $("adminNewPassInput").value = "";
    showToast("💾 管理者設定を保存しました（全端末反映）");
  } catch (e) { showToast("❌ 保存エラー: " + e.message); }
};

// ===== タブ切り替え =====
document.querySelectorAll(".tab-btn").forEach((btn) => {
  btn.onclick = () => {
    document.querySelectorAll(".tab-btn").forEach((b) => b.classList.remove("active"));
    document.querySelectorAll(".tab-panel").forEach((p) => p.classList.add("hidden"));
    btn.classList.add("active");
    $("tab-" + btn.dataset.tab).classList.remove("hidden");
    saveWebDevicePrefs();
    if (btn.dataset.tab !== "remote" && rtcPc && activeSessionMode !== "camera_live") stopRtcSession(true, true);
    if (btn.dataset.tab !== "camera" && rtcPc && activeSessionMode === "camera_live") stopRtcSession(true, true);
  };
});

// ===== Firestore リアルタイム購読 =====
function subscribeSelectedDevice(uid, deviceId) {
  deviceUnsubs.forEach((f) => { try { f && f(); } catch {} }); deviceUnsubs = [];
  if (!deviceId) { allApps = []; renderApps(); return; }

  deviceUnsubs.push(onSnapshot(doc(db, "users", uid, "devices", deviceId, "meta", "apps"), (snap) => {
    allApps = snap.exists() ? (snap.data().items || []) : [];
    renderApps();
  }, () => {}));

  deviceUnsubs.push(onSnapshot(
    query(collection(db, "users", uid, "devices", deviceId, "access_logs"), orderBy("createdAt", "desc"), limit(30)),
    (snap) => {
      const list = $("accessLogList"); list.innerHTML = "";
      if (snap.empty) { list.innerHTML = `<div class="muted">アクセス履歴はまだありません。</div>`; return; }
      snap.forEach((docSnap) => {
        const l = docSnap.data();
        const div = document.createElement("div"); div.className = "item";
        const time = l.createdAt?.toDate ? l.createdAt.toDate().toLocaleString("ja-JP") : "たった今";
        const isFail = (l.authSuccess === false || l.status === "denied" || l.status === "auth_failed");
        const isOk = (l.authSuccess === true || l.status === "auth_success");
        const color = isFail ? "var(--danger)" : isOk ? "var(--success)" : l.status === "start" ? "var(--accent)" : "var(--muted)";
        const authBadge = isOk
          ? `<span class="badge" style="color:var(--success);border-color:var(--success)">✅ パス成功</span>`
          : isFail ? `<span class="badge" style="color:var(--danger);border-color:var(--danger)">❌ パス失敗</span>` : "";
        div.innerHTML = `<div class="item-meta"><strong>${escapeHtml(l.viewerName || "別端末")}</strong><span>${time}</span></div><div class="row" style="justify-content:space-between"><span style="color:${color};font-weight:700">${escapeHtml(l.action || "アクセス")}</span>${authBadge}</div>`;
        list.appendChild(div);
      });
    }, () => {}
  ));
}

function subscribeBase(uid) {
  unsubs.push(onSnapshot(collection(db, "users", uid, "devices"), (snap) => {
    devices = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
    renderDeviceGate();
    renderAdminDevices();
    updateGateVsWorkspace();
    if (getActiveDevice()) renderDashboard();
  }, (err) => showWebError("端末一覧の読み込み失敗: " + err.message)));

  // 発行済みワンタイム招待リンク履歴をリアルタイム購読
  unsubs.push(onSnapshot(query(collection(db, "invites"), where("hostUid", "==", uid)), (snap) => {
    myInvites = snap.docs.map((d) => ({ code: d.id, ...d.data() }))
      .sort((a, b) => ((b.createdAt?.toMillis?.() || b.createdAtMs || 0) - (a.createdAt?.toMillis?.() || a.createdAtMs || 0)));
    renderWebInviteHistory();
  }, () => {}));

  // ログイン中端末一覧＋自分の強制ログアウト監視
  unsubs.push(onSnapshot(collection(db, "users", uid, "sessions"), (snap) => {
    allSessions = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
    const mine = allSessions.find((s) => s.id === webSessionId);
    if (mine && typeof mine.nicknameUpdatedAt === "number" && mine.nicknameUpdatedAt > getMyNicknameUpdatedAt()) {
      setMyLocalNickname(mine.nickname || "", mine.nicknameUpdatedAt);
    }
    if (mine && mine.forceLogout === true) {
      setDoc(doc(db, "users", uid, "sessions", webSessionId), { forceLogout: false, online: false }, { merge: true }).catch(() => {});
      showToast("🛡️ 管理者からログアウトされました");
      doLogout();
      return;
    }
    allSessions.sort((a, b) => ((isSessionOnline(b) ? 1 : 0) - (isSessionOnline(a) ? 1 : 0)) || ((b.lastSeen?.toMillis?.() || 0) - (a.lastSeen?.toMillis?.() || 0)));
    renderSessionsLists();
  }, () => {}));

  unsubs.push(onSnapshot(query(collection(db, "users", uid, "notifications"), orderBy("createdAt", "desc"), limit(60)), (snap) => {
    allNotifs = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
    if (allNotifs.length > 0 && lastNotifId && allNotifs[0].id !== lastNotifId) {
      const top = allNotifs[0];
      if (!mutedPkgs.has(top.packageName) && "Notification" in window && Notification.permission === "granted") {
        new Notification(`${top.appName || "通知"}: ${top.title || ""}`, { body: top.text || "" });
      }
    }
    if (allNotifs.length > 0) lastNotifId = allNotifs[0].id;
    renderNotifs();
  }, () => {}));

  unsubs.push(onSnapshot(doc(db, "users", uid, "settings", "security"), (snap) => {
    if (snap.exists()) {
      const s = snap.data();
      sharedAccessPassHash = s.accessPassHash || "";
      sharedAdminPassHash = s.adminPassHash || "";
      sharedNotice = s.notice || "";
      sharedLatestVersion = s.latestVersion || "1.8.1";
    } else { sharedAccessPassHash = ""; sharedAdminPassHash = ""; }
    const bannerTxt = sharedNotice || systemConfigCache.notice || "";
    $("announceBanner").classList.toggle("hidden", !bannerTxt);
    $("announceText").textContent = bannerTxt;
    if (adminModeOn) fillAdminFields();
    if (unlockedDeviceId) getActiveDevice();
  }, () => {}));

  unsubs.push(onSnapshot(doc(db, "users", uid, "settings", "alerts"), (snap) => {
    if (snap.exists()) { $("batLowInput").value = snap.data().batLow ?? 20; $("batHighInput").value = snap.data().batHigh ?? 80; }
  }, () => {}));

  unsubs.push(onSnapshot(query(collection(db, "users", uid, "camera_snaps"), orderBy("createdAt", "desc"), limit(12)), (snap) => {
    const list = $("camSnapList"); list.innerHTML = "";
    snap.forEach((docSnap) => {
      const c = docSnap.data(), div = document.createElement("div"); div.className = "item";
      const time = c.createdAt?.toDate ? c.createdAt.toDate().toLocaleString("ja-JP") : "保存中";
      div.innerHTML = `<div class="item-meta"><span>📷 ${escapeHtml(c.facing)} (${escapeHtml(c.deviceName)})</span><span>${time}</span></div><img class="cam-preview" src="${c.imageData}" /><div class="row mt"><a href="${c.imageData}" download="cam-${Date.now()}.jpg"><button class="sm primary">⬇ 保存</button></a><button class="sm del-cam" style="color:var(--danger)">削除</button></div>`;
      div.querySelector(".del-cam").onclick = () => deleteDoc(doc(db, "users", uid, "camera_snaps", docSnap.id));
      list.appendChild(div);
    });
  }, () => {}));

  unsubs.push(onSnapshot(query(collection(db, "users", uid, "clipboard"), orderBy("createdAt", "desc"), limit(30)), (snap) => {
    const list = $("clipList"); list.innerHTML = "";
    snap.forEach((docSnap) => {
      const c = docSnap.data(), div = document.createElement("div"); div.className = "item";
      const time = c.createdAt?.toDate ? c.createdAt.toDate().toLocaleString("ja-JP") : "";
      div.innerHTML = `<div class="item-meta"><span>${escapeHtml(c.source)}</span><span>${time}</span></div><div style="white-space:pre-wrap;margin-bottom:8px">${escapeHtml(c.text)}</div><div class="row"><button class="sm copy-c">コピー</button><button class="sm push-c">スマホへ送る</button><button class="sm del-c" style="color:var(--danger)">削除</button></div>`;
      div.querySelector(".copy-c").onclick = () => { navigator.clipboard.writeText(c.text || ""); showToast("コピーしました"); };
      div.querySelector(".push-c").onclick = () => sendCommand("set_clipboard", { text: c.text || "" });
      div.querySelector(".del-c").onclick = () => deleteDoc(doc(db, "users", uid, "clipboard", docSnap.id));
      list.appendChild(div);
    });
  }, () => {}));

  unsubs.push(onSnapshot(query(collection(db, "users", uid, "timeline"), orderBy("createdAt", "desc"), limit(50)), (snap) => {
    const list = $("tlList"); list.innerHTML = "";
    snap.forEach((docSnap) => {
      const t = docSnap.data(), div = document.createElement("div"); div.className = "item";
      const time = t.createdAt?.toDate ? t.createdAt.toDate().toLocaleString("ja-JP") : "";
      let body = "";
      if (t.text) body += `<div style="white-space:pre-wrap">${escapeHtml(t.text).replace(/(https?:\/\/[^\s]+)/g, '<a href="$1" target="_blank">$1</a>')}</div>`;
      if (t.fileData && t.fileName) {
        const ft = t.fileType || "";
        if (ft.startsWith("image/")) body += `<img class="timeline-img" src="${t.fileData}" />`;
        else if (ft.startsWith("audio/")) body += `<audio controls style="width:100%;margin-top:8px" src="${t.fileData}"></audio>`;
        body += `<div class="mt"><a href="${t.fileData}" download="${escapeHtml(t.fileName)}"><button class="sm primary">⬇ ${escapeHtml(t.fileName)}</button></a></div>`;
      }
      div.innerHTML = `<div class="item-meta"><span>${escapeHtml(t.sender)}</span><span>${time}</span></div>${body}<div class="row mt"><button class="sm del-t" style="color:var(--danger)">削除</button></div>`;
      div.querySelector(".del-t").onclick = () => deleteDoc(doc(db, "users", uid, "timeline", docSnap.id));
      list.appendChild(div);
    });
  }, () => {}));

  unsubs.push(onSnapshot(doc(db, "system", "config"), (s) => {
    if (!s.exists()) return;
    systemConfigCache = { ...systemConfigCache, ...s.data() };
    const bannerTxt = sharedNotice || systemConfigCache.notice || "";
    $("announceBanner").classList.toggle("hidden", !bannerTxt);
    $("announceText").textContent = bannerTxt;
  }, () => {}));
}

function renderDashboard() {
  const d = getActiveDevice();
  if (!d) return;

  // 相手表示中アプリ＆ブラウザURLのリアルタイム更新（ダッシュボード＆画面共有バー両方）
  const appLabel = d.currentAppName ? `📱 ${d.currentAppName} (${d.currentAppPkg || ""})` : "取得待ち（相手スマホでユーザー補助ONが必要）";
  $("dashFgApp").textContent = appLabel;
  const fgUrl = d.currentBrowserUrl || "";
  $("dashFgUrlWrap").classList.toggle("hidden", !fgUrl);
  if (fgUrl) {
    $("dashFgUrlLink").href = fgUrl;
    $("dashFgUrlLink").textContent = "🌐 " + fgUrl;
    $("dashFgUrlOpenBtn").onclick = () => window.open(fgUrl, "_blank");
    $("dashFgUrlCopyBtn").onclick = () => { navigator.clipboard?.writeText(fgUrl); showToast("📋 URLをコピーしました"); };
  }
  const hasFg = !!(d.currentAppName || fgUrl);
  $("remoteFgBar").classList.toggle("hidden", !hasFg);
  if (hasFg) {
    $("remoteFgText").textContent = fgUrl ? `📱 ${d.currentAppName || "ブラウザ"} ｜ 🌐 ${fgUrl}` : `📱 表示中: ${d.currentAppName}`;
    $("remoteFgOpenLink").classList.toggle("hidden", !fgUrl);
    $("remoteFgCopyBtn").classList.toggle("hidden", !fgUrl);
    if (fgUrl) {
      $("remoteFgOpenLink").href = fgUrl;
      $("remoteFgCopyBtn").onclick = () => { navigator.clipboard?.writeText(fgUrl); showToast("📋 URLをコピーしました"); };
    }
  }

  // 相手プライバシー隠し状態同期
  webHostPrivacyOn = !!d.privacyMode;
  $("webPrivacyToggleBtn").textContent = webHostPrivacyOn ? "👁️ 相手隠し:ON" : "🙈 相手隠し:OFF";
  $("remotePrivacyVeil").classList.toggle("hidden", !webHostPrivacyOn || activeSessionMode === "voice_call" || activeSessionMode === "video_call");

  // 接続中の視聴者一覧（個別操作権＆個別切断）
  const vList = $("dashActiveViewersList");
  vList.innerHTML = "";
  const viewers = Array.isArray(d.activeViewers) ? d.activeViewers : [];
  if (!viewers.length) {
    vList.innerHTML = `<div class="muted">現在画面共有・通話に接続中の視聴者はいません</div>`;
  } else {
    viewers.forEach((v) => {
      const item = document.createElement("div");
      item.className = "item";
      item.style.padding = "8px 10px";
      item.innerHTML = `<div class="row" style="justify-content:space-between"><div><strong>${escapeHtml(v.viewerName || "別端末")}</strong><div class="muted" style="font-size:0.75rem">${v.canControl ? "🎮 操作OK" : "👀 見る専"} (${escapeHtml(v.sessionMode || "screen")})</div></div><div class="row"><button class="sm toggle-v-ctl">${v.canControl ? "👀見る専へ" : "👆操作OK"}</button><button class="sm danger kick-v-btn">⛔切断</button></div></div>`;
      item.querySelector(".toggle-v-ctl").onclick = () => sendCommand("set_viewer_control", { sessionId: v.sessionId, allowed: !v.canControl });
      item.querySelector(".kick-v-btn").onclick = () => sendCommand("kick_viewer", { sessionId: v.sessionId, reason: "Web側から個別切断されました" });
      vList.appendChild(item);
    });
  }

  const bat = d.battery ?? 0;
  $("stBattery").textContent = `${bat}% ${d.isCharging ? "⚡充電中" : ""}`;
  $("barBattery").style.width = `${bat}%`;
  $("stTemp").textContent = `${d.batteryTemp ?? "--"}°C / ${isOnline(d) ? "🟢 オンライン" : "⚪ オフライン"}`;
  const stTotal = d.storageTotalMb || 1, stFree = d.storageFreeMb || 0;
  $("stStorage").textContent = `空き ${(stFree / 1024).toFixed(1)} GB / ${(stTotal / 1024).toFixed(1)} GB`;
  $("barStorage").style.width = `${Math.min(100, Math.round(((stTotal - stFree) / stTotal) * 100))}%`;
  const ramTotal = d.ramTotalMb || 1, ramUsed = d.ramUsedMb || 0;
  $("stRam").textContent = `${(ramUsed / 1024).toFixed(1)} GB / ${(ramTotal / 1024).toFixed(1)} GB`;
  $("barRam").style.width = `${Math.min(100, Math.round((ramUsed / ramTotal) * 100))}%`;
  $("stNet").textContent = `${d.wifiSsid || "Wi-Fi"} (${d.localIp || "--"}:${d.serverPort || 8080})`;

  const remoteOk = d.remoteControlReady ?? false;
  const ok = (v) => v ? "🟢許可" : "⚪未許可";
  const viewRow = d.isBeingViewed ? `<div style="color:var(--danger);font-weight:700">🔴 アクセス中: ${escapeHtml(d.activeViewerName || "別端末")} (${escapeHtml(d.activeSessionMode || "")})</div>` : "";
  $("stPermGrid").innerHTML = `${viewRow}<div><strong>🔐 相手スマホの許可状況</strong></div>`
    + `<div>🔒 パス保護: ${d.accessPassEnabled ? "🟢ON" : "⚪OFF"} / 🖥️ 画面共有: ${d.screenSharing ? "🟢ON" : "⚪OFF"} / 🙈隠し: ${d.privacyMode ? "ON" : "OFF"}</div>`
    + `<div>👆 遠隔タッチ＆アプリ検知: ${ok(remoteOk)} / 相手許可SW: ${d.hostAllowRemote === false ? "⚪OFF" : "🟢ON"}</div>`
    + `<div>🎤 マイク: ${ok(d.permMic)} / 📷 カメラ: ${ok(d.permCamera)} / 🔊 BGM: ${d.hostBgmEnabled === false ? "⚪OFF" : "🟢ON"}</div>`
    + `<div>🔔 通知: ${ok(d.permNotifListener)} / 📁 ファイル: ${ok(d.permStorage)} / 🔕 音量制御: ${ok(d.permDndPolicy)}</div>`;

  const locked = Date.now() < volLockUntil;
  if (d.volMediaMax) $("volMediaRange").max = d.volMediaMax;
  if (!locked && d.volMedia !== undefined) { $("volMediaRange").value = d.volMedia; $("volMediaVal").textContent = d.volMedia; }
  if (d.volRingMax) $("volRingRange").max = d.volRingMax;
  if (!locked && d.volRing !== undefined) { $("volRingRange").value = d.volRing; $("volRingVal").textContent = d.volRing; }
  $("volErrorText").textContent = d.lastVolumeError ? "⚠️ " + d.lastVolumeError : "";

  const lanUrl = d.localIp ? `http://${d.localIp}:${d.serverPort || 8080}/?token=${encodeURIComponent(d.serverToken || "")}` : "";
  $("lanUrlText").textContent = lanUrl || "ローカルIP未取得";
  $("openLanBtn").onclick = () => lanUrl ? window.open(lanUrl, "_blank") : showToast("IP未取得");
  $("copyLanBtn").onclick = () => { if (lanUrl) { navigator.clipboard.writeText(lanUrl); showToast("コピーしました"); } };
}

async function sendCommand(type, payload = {}, silent = false) {
  const d = getActiveDevice();
  if (!currentUser || !d) return !silent && showToast("機種を選択してください");
  const fullPayload = { ...payload, viewerName: getMyViewerName() };
  if (unlockedPassHash) fullPayload.passHash = unlockedPassHash;
  await addDoc(collection(db, "users", currentUser.uid, "devices", d.id, "commands"), {
    type, payload: fullPayload, status: "pending", createdAt: serverTimestamp()
  });
  if (!silent) showToast("送信しました！");
}

// ===== WebRTC 共通エンジン =====
function unlockIosAudioInGesture() {
  try {
    if (!webAudioCtx) {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (AC) webAudioCtx = new AC();
    }
    if (webAudioCtx && webAudioCtx.state === "suspended") webAudioCtx.resume().catch(() => {});
    const aud = $("remoteVoiceAudio");
    if (aud) { aud.muted = false; aud.volume = 1.0; aud.play().catch(() => {}); }
  } catch {}
}

function playBgmPcmChunk(arrayBuf) {
  if (!webBgmOn || webHostPrivacyOn || !arrayBuf || arrayBuf.byteLength < 2) return;
  try {
    if (!webAudioCtx) {
      const AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return;
      webAudioCtx = new AC();
      webNextPlayTime = webAudioCtx.currentTime + 0.05;
    }
    if (webAudioCtx.state === "suspended") webAudioCtx.resume().catch(() => {});
    const i16 = new Int16Array(arrayBuf);
    const f32 = new Float32Array(i16.length);
    for (let i = 0; i < i16.length; i++) f32[i] = i16[i] / 32768.0;
    const buf = webAudioCtx.createBuffer(1, f32.length, 32000);
    buf.getChannelData(0).set(f32);
    const src = webAudioCtx.createBufferSource();
    src.buffer = buf;
    src.connect(webAudioCtx.destination);
    const now = webAudioCtx.currentTime;
    if (webNextPlayTime < now || webNextPlayTime > now + 0.35) webNextPlayTime = now + 0.04;
    src.start(webNextPlayTime);
    webNextPlayTime += buf.duration;
  } catch {}
}

async function acquireWebMicInGesture() {
  if (webMicTrack && webMicTrack.readyState === "live") { webMicTrack.enabled = true; return webMicTrack; }
  const s = await navigator.mediaDevices.getUserMedia({ audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true } });
  webMicTrack = s.getAudioTracks()[0] || null;
  if (webMicTrack) webMicTrack.enabled = true;
  return webMicTrack;
}
async function acquireWebCamInGesture() {
  if (webCamTrack && webCamTrack.readyState === "live") { webCamTrack.enabled = true; return webCamTrack; }
  const s = await navigator.mediaDevices.getUserMedia({ video: { facingMode: webCamFacing, width: { ideal: 640 }, height: { ideal: 480 } } });
  webCamTrack = s.getVideoTracks()[0] || null;
  if (webCamTrack) webCamTrack.enabled = true;
  return webCamTrack;
}
function stopWebLocalTracks() {
  if (webMicTrack) { try { webMicTrack.stop(); } catch {} webMicTrack = null; }
  if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
  refreshWebCallUi();
}

function refreshWebCallUi() {
  $("webBgmToggle").textContent = webBgmOn ? "🔊 BGM:ON" : "🔇 BGM:OFF";
  $("webMicToggle").textContent = webMicOn ? "🎤 マイク:ON" : "🎤 マイク:OFF";
  $("webCamToggle").textContent = webCamOn ? "📷 カメラ:ON" : "📷 カメラ:OFF";
  $("webCamFlipBtn").classList.toggle("hidden", !webCamOn);
  $("webPointerToggle").textContent = (webPointerOn || webViewOnly || !webHostAllowsRemote) ? "🔴 ポインター:ON" : "🔴 ポインター:OFF";
  $("webPointerToggle").classList.toggle("warn", webPointerOn || webViewOnly || !webHostAllowsRemote);
  const isCall = (activeSessionMode === "voice_call" || activeSessionMode === "video_call");
  $("webRemoteControlArea").classList.toggle("hidden", isCall || webViewOnly || !webHostAllowsRemote);

  const myCam = $("myCamVideo");
  const showMyCam = webCamTrack && webCamTrack.readyState === "live" && (webCamOn || activeSessionMode === "video_call");
  if (showMyCam) {
    if (!myCam.srcObject) myCam.srcObject = new MediaStream([webCamTrack]);
    myCam.classList.remove("hidden");
    myCam.play().catch(() => {});
  } else {
    myCam.srcObject = null; myCam.classList.add("hidden");
  }
}

function sendRtcControl(dcObj, fsType, fsPayload) {
  const isCall = (activeSessionMode === "voice_call" || activeSessionMode === "video_call" || activeSessionMode === "camera_live");
  if ((isCall || webViewOnly || !webHostAllowsRemote) && ["tap", "swipe", "nav", "text"].includes(dcObj?.type)) return;
  if (rtcCtrlDc && rtcCtrlDc.readyState === "open") { rtcCtrlDc.send(JSON.stringify(dcObj)); return; }
  if (fsType) sendCommand(fsType, fsPayload, true);
}

function stopRtcSession(sendBye = false, resetMode = true) {
  if (isRecording && mediaRecorder) { try { mediaRecorder.stop(); } catch {} isRecording = false; $("webRecBtn").textContent = "⏺ 録画"; $("webRecBtn").classList.remove("danger"); }
  if (sendBye && activeSessionId) {
    try { if (rtcCtrlDc && rtcCtrlDc.readyState === "open") rtcCtrlDc.send(JSON.stringify({ type: "bye" })); } catch {}
    sendCommand("webrtc_leave", { sessionId: activeSessionId }, true);
    activeSessionId = "";
  }
  if (statsTimer) { clearInterval(statsTimer); statsTimer = null; }
  rtcUnsubs.forEach((f) => { try { f && f(); } catch {} }); rtcUnsubs = [];
  if (rtcCtrlDc) { try { rtcCtrlDc.close(); } catch {} rtcCtrlDc = null; }
  if (rtcBgmDc) { try { rtcBgmDc.close(); } catch {} rtcBgmDc = null; }
  if (rtcPc) { try { rtcPc.close(); } catch {} rtcPc = null; }
  webCamSender = null; webMicSender = null;

  $("remoteVideo").srcObject = null; $("remoteVideo").classList.add("hidden");
  $("hostCamVideo").srcObject = null; $("hostCamVideo").classList.add("hidden");
  $("videoPlaceholder").classList.remove("hidden");
  $("rtcHud").textContent = "⚪ 未接続";

  $("liveCamVideo").srcObject = null; $("liveCamVideo").classList.add("hidden");
  $("liveCamPlaceholder").classList.remove("hidden");
  $("liveCamHud").textContent = "⚪ 停止中";
  $("liveCamFlipBtn").classList.add("hidden");
  $("liveCamSnapBtn").classList.add("hidden");
  $("liveCamStopBtn").classList.add("hidden");

  if (resetMode) { activeSessionMode = "screen"; refreshWebCallUi(); }
}

async function startRtcSession(mode, opts = {}) {
  stopRtcSession(true, false);
  activeSessionMode = mode;

  const d = getActiveDevice();
  if (!d || !currentUser) return showToast("機種を選択してください");

  const isCall = (mode === "voice_call" || mode === "video_call");
  const isCamLive = (mode === "camera_live");
  const effViewOnly = (isCall || isCamLive) ? true : ($("rtcViewOnly").value === "view");
  const effMicOn = (opts.forceMic !== undefined) ? opts.forceMic : webMicOn;
  const effCamOn = (opts.forceCam !== undefined) ? opts.forceCam : webCamOn;
  const wantVoice = !isCamLive && (isCall || effMicOn || webHostNeedsVoice);
  const wantCam = !isCamLive && ((mode === "video_call") || effCamOn || webHostNeedsCam);
  refreshWebCallUi();

  if (isCamLive) {
    $("liveCamHud").textContent = "🔄 ライブカメラ接続中...";
    $("liveCamPlaceholder").textContent = "相手スマホのカメラを起動しています...";
    $("liveCamStopBtn").classList.remove("hidden");
  } else {
    $("rtcHud").textContent = mode === "voice_call" ? "📞 音声通話発信中..." : mode === "video_call" ? "📹 ビデオ通話発信中..." : "🔄 画面共有接続中...";
    $("videoPlaceholder").textContent = isCall ? "相手スマホへ通話を接続しています..." : "映像・音声ストリームを確立しています...";
  }

  const sessionId = "w_" + Date.now();
  activeSessionId = sessionId;
  const sessionRef = doc(db, "users", currentUser.uid, "devices", d.id, "webrtc", sessionId);

  const pc = new RTCPeerConnection({
    iceServers: [{ urls: "stun:stun.l.google.com:19302" }, { urls: "stun:stun1.l.google.com:19302" }, { urls: "stun:stun2.l.google.com:19302" }]
  });
  rtcPc = pc;

  if (!isCall) pc.addTransceiver("video", { direction: "recvonly" });
  if (wantCam) {
    if (effCamOn && webCamTrack && webCamTrack.readyState === "live") webCamSender = pc.addTrack(webCamTrack, new MediaStream([webCamTrack]));
    else webCamSender = pc.addTransceiver("video", { direction: "recvonly" }).sender;
  }
  if (wantVoice) {
    if (effMicOn && webMicTrack && webMicTrack.readyState === "live") webMicSender = pc.addTrack(webMicTrack, new MediaStream([webMicTrack]));
    else webMicSender = pc.addTransceiver("audio", { direction: "recvonly" }).sender;
  }

  rtcCtrlDc = pc.createDataChannel("control", { ordered: true });
  rtcCtrlDc.onopen = () => {
    sendRtcControl({ type: "bgm_pref", enabled: !isCall && !isCamLive && webBgmOn }, null, {});
    sendRtcControl({ type: "viewer_cam", enabled: !isCamLive && effCamOn && !!webCamTrack }, null, {});
  };
  rtcCtrlDc.onmessage = (ev) => {
    try {
      const msg = JSON.parse(ev.data);
      if (msg.type === "host_kick") {
        showToast("⛔ " + (msg.reason || "相手側で接続が終了されました"));
        stopRtcSession(false, true); stopWebLocalTracks(); activeSessionId = "";
      } else if (msg.type === "host_remote_allowed") {
        webHostAllowsRemote = !!msg.enabled; refreshWebCallUi();
      } else if (msg.type === "privacy_mode") {
        webHostPrivacyOn = !!msg.enabled;
        $("remotePrivacyVeil").classList.toggle("hidden", !webHostPrivacyOn || isCall || isCamLive);
      } else if (msg.type === "pointer") {
        showPointerOnStage($("remoteVideo"), $("remotePointerDot"), $("remotePointerLabel"), msg.x, msg.y, msg.label);
      } else if (msg.type === "host_cam") {
        if (!msg.enabled) webHostNeedsCam = false;
        if (!isCall && !isCamLive) $("hostCamVideo").classList.toggle("hidden", !msg.enabled);
      } else if (msg.type === "host_mic_off") {
        webHostNeedsVoice = false;
        if (!webMicOn && !isCall && !isCamLive) startRtcSession("screen");
      } else if (msg.type === "renegotiate") {
        if (msg.reason === "host_mic") webHostNeedsVoice = true;
        if (msg.reason === "host_cam") webHostNeedsCam = true;
        if (msg.reason === "host_voice_off") webHostNeedsVoice = false;
        startRtcSession(activeSessionMode, opts);
      }
    } catch {}
  };

  if (!isCall && !isCamLive) {
    rtcBgmDc = pc.createDataChannel("bgm", { ordered: false, maxRetransmits: 0 });
    rtcBgmDc.binaryType = "arraybuffer";
    rtcBgmDc.onmessage = (ev) => {
      if (ev.data instanceof ArrayBuffer) playBgmPcmChunk(ev.data);
      else if (ev.data instanceof Blob) ev.data.arrayBuffer().then(playBgmPcmChunk);
    };
  }

  let gotMain = false;
  pc.ontrack = (ev) => {
    const mid = ev.transceiver?.mid;
    const stream = (ev.streams && ev.streams[0]) ? ev.streams[0] : new MediaStream([ev.track]);
    if (ev.track.kind === "audio") {
      const aud = $("remoteVoiceAudio");
      aud.srcObject = stream; aud.muted = false; aud.volume = 1.0; aud.play().catch(() => {});
    } else if (ev.track.kind === "video") {
      if (isCamLive) {
        const lv = $("liveCamVideo");
        lv.srcObject = stream; lv.classList.remove("hidden");
        $("liveCamPlaceholder").classList.add("hidden");
        $("liveCamFlipBtn").classList.remove("hidden");
        $("liveCamSnapBtn").classList.remove("hidden");
        lv.play().catch(() => {});
        return;
      }
      if (isCall || mid === "0" || (!mid && !gotMain)) {
        gotMain = true;
        const v = $("remoteVideo");
        v.srcObject = stream; v.classList.remove("hidden");
        $("videoPlaceholder").classList.add("hidden");
        v.play().catch(() => {});
      } else {
        const cv = $("hostCamVideo");
        cv.srcObject = stream; cv.classList.remove("hidden"); cv.play().catch(() => {});
      }
    }
  };

  pc.onicecandidate = (ev) => {
    if (ev.candidate) {
      addDoc(collection(sessionRef, "viewerCandidates"), { sdpMid: ev.candidate.sdpMid, sdpMLineIndex: ev.candidate.sdpMLineIndex, candidate: ev.candidate.candidate }).catch(() => {});
    }
  };

  let callStartTs = 0;
  pc.oniceconnectionstatechange = () => {
    if (pc.iceConnectionState === "connected" || pc.iceConnectionState === "completed") {
      callStartTs = Date.now(); prevBytes = 0; prevStatsTs = 0;
      if (mode === "voice_call") $("videoPlaceholder").textContent = "📞 音声通話中（ミュートや切断は上のボタンから操作できます）";
      if (statsTimer) clearInterval(statsTimer);
      statsTimer = setInterval(async () => {
        if (!rtcPc) return;
        if (mode === "voice_call") {
          const sec = Math.floor((Date.now() - callStartTs) / 1000);
          $("rtcHud").textContent = `📞 音声通話中 ${String(Math.floor(sec / 60)).padStart(2, "0")}:${String(sec % 60).padStart(2, "0")}`;
          return;
        }
        const stats = await rtcPc.getStats();
        let best = null;
        stats.forEach((st) => {
          if (st.type === "inbound-rtp" && (st.kind === "video" || st.mediaType === "video")) {
            if (!best || ((st.frameWidth || 0) * (st.frameHeight || 0)) >= ((best.frameWidth || 0) * (best.frameHeight || 0))) best = st;
          }
        });
        if (best && best.frameWidth > 0) {
          const now = Date.now();
          let mbps = 0;
          if (prevStatsTs > 0 && now > prevStatsTs && best.bytesReceived >= prevBytes) {
            mbps = ((best.bytesReceived - prevBytes) * 8) / ((now - prevStatsTs) * 1000);
          }
          prevBytes = best.bytesReceived || 0; prevStatsTs = now;
          const hudText = `${webHostPrivacyOn ? "🙈" : isCamLive ? "📷" : mode === "video_call" ? "📹" : ((webPointerOn || effViewOnly || !webHostAllowsRemote) ? "🔴👀" : "🎮")} ${best.frameWidth}x${best.frameHeight} | ${Math.round(best.framesPerSecond || 0)}fps | ${mbps.toFixed(1)}Mbps`;
          if (isCamLive) $("liveCamHud").textContent = hudText; else $("rtcHud").textContent = hudText;
        }
      }, 1000);
    } else if (pc.iceConnectionState === "failed") {
      if (isCamLive) $("liveCamHud").textContent = "🔴 接続失敗";
      else $("rtcHud").textContent = "🔴 接続失敗（再接続してください）";
    }
  };

  const offer = await pc.createOffer();
  await pc.setLocalDescription(offer);
  await setDoc(sessionRef, { offer: { type: offer.type, sdp: offer.sdp }, status: "offering", createdAt: serverTimestamp() });
  await sendCommand("webrtc_join", {
    sessionId, priority: $("rtcPriority").value, shortSide: Number($("rtcRes").value), fps: Number($("rtcFps").value),
    wantBgm: !isCall && !isCamLive && webBgmOn, wantVoice, sessionMode: mode, viewOnly: effViewOnly, camFacing: liveCamFacing
  }, true);

  let applied = false;
  rtcUnsubs.push(onSnapshot(sessionRef, async (snap) => {
    if (!snap.exists()) return;
    const data = snap.data();
    if (data.status === "auth_failed") { lockWorkspace("🔒 アクセスパスワードが違います。再認証してください。"); return; }
    if (data.status === "ended_by_host") { showToast("⛔ 相手側で接続が終了されました"); stopRtcSession(false, true); stopWebLocalTracks(); activeSessionId = ""; return; }
    if (data.status === "screen_share_off") { $("rtcHud").textContent = "⚪ 相手の画面共有がOFFです"; return; }
    if (data.status === "error") { const msg = "🔴 相手エラー: " + (data.error || "不明"); if (isCamLive) $("liveCamHud").textContent = msg; else $("rtcHud").textContent = msg; return; }
    if (!applied && data.answer?.sdp) { applied = true; await pc.setRemoteDescription(new RTCSessionDescription(data.answer)); }
  }, (err) => showWebError("WebRTC監視エラー: " + err.message)));

  rtcUnsubs.push(onSnapshot(collection(sessionRef, "hostCandidates"), (snap) => {
    snap.docChanges().forEach((chg) => {
      if (chg.type === "added") {
        const c = chg.doc.data();
        pc.addIceCandidate(new RTCIceCandidate({ sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex, candidate: c.candidate })).catch(() => {});
      }
    });
  }, () => {}));
}

// ===== ライブカメラ =====
$("liveCamStartBtn").onclick = () => { liveCamFacing = $("camFacingSelect").value; saveWebDevicePrefs(); startRtcSession("camera_live"); };
$("liveCamFlipBtn").onclick = () => {
  liveCamFacing = (liveCamFacing === "back") ? "front" : "back";
  $("camFacingSelect").value = liveCamFacing; saveWebDevicePrefs();
  sendRtcControl({ type: "cam_flip" }, null, {});
  showToast(`🔄 カメラを切り替えました (${liveCamFacing === "front" ? "前面" : "背面"})`);
};
$("liveCamSnapBtn").onclick = async () => {
  const v = $("liveCamVideo"), d = getActiveDevice();
  if (!v || !v.videoWidth || !currentUser || !d) return showToast("映像の受信待ちです");
  const canvas = document.createElement("canvas");
  canvas.width = v.videoWidth; canvas.height = v.videoHeight;
  canvas.getContext("2d").drawImage(v, 0, 0, canvas.width, canvas.height);
  await addDoc(collection(db, "users", currentUser.uid, "camera_snaps"), {
    facing: liveCamFacing, deviceName: d.name || d.model || "Android", imageData: canvas.toDataURL("image/jpeg", 0.78), createdAt: serverTimestamp()
  });
  showToast("📸 ライブ映像をシャッター保存しました！");
};
$("liveCamStopBtn").onclick = () => stopRtcSession(true, true);

// ===== 画面共有・通話・ポインター・スクショ＆録画・プライバシー隠し =====
document.querySelectorAll(".web-pre").forEach((btn) => {
  btn.onclick = () => { $("rtcPriority").value = btn.dataset.p; $("rtcRes").value = btn.dataset.r; $("rtcFps").value = btn.dataset.f; saveWebDevicePrefs(); showToast(`プリセット選択: ${btn.textContent}`); };
});
$("webVoiceCallBtn").onclick = async () => {
  unlockIosAudioInGesture(); webHostNeedsVoice = false; webHostNeedsCam = false;
  if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
  try { await acquireWebMicInGesture(); } catch (e) { return showToast("マイク許可が必要です: " + e.message); }
  startRtcSession("voice_call", { forceMic: true, forceCam: false });
};
$("webVideoCallBtn").onclick = async () => {
  unlockIosAudioInGesture(); webHostNeedsVoice = false; webHostNeedsCam = false;
  try { await acquireWebMicInGesture(); } catch (e) { return showToast("マイク許可が必要です: " + e.message); }
  let callCamOk = false;
  try { await acquireWebCamInGesture(); callCamOk = true; } catch { showToast("カメラ許可なし（受信のみで開始）"); }
  startRtcSession("video_call", { forceMic: true, forceCam: callCamOk });
};
$("webRtcStartBtn").onclick = async () => {
  unlockIosAudioInGesture(); saveWebDevicePrefs(); webHostNeedsVoice = false; webHostNeedsCam = false;
  try { if (webMicOn) await acquireWebMicInGesture(); if (webCamOn) await acquireWebCamInGesture(); }
  catch (e) { showToast("マイク/カメラ許可が必要です: " + e.message); }
  startRtcSession("screen");
};
$("webRtcStopBtn").onclick = () => { stopRtcSession(true, true); stopWebLocalTracks(); refreshWebCallUi(); };
$("webFullscreenBtn").onclick = () => {
  const st = $("remoteStage");
  if (!document.fullscreenElement) (st.requestFullscreen || st.webkitRequestFullscreen)?.call(st);
  else (document.exitFullscreen || document.webkitExitFullscreen)?.call(document);
};
$("webPointerToggle").onclick = () => {
  webPointerOn = !webPointerOn;
  refreshWebCallUi();
  showToast(webPointerOn ? "🔴 レーザーポインターON（映像クリックで相手画面を指示）" : "ポインターOFF");
};
$("webShotBtn").onclick = () => takeVideoScreenshot($("remoteVideo"), "LinkerScreen");
$("webRecBtn").onclick = () => toggleVideoRecording($("remoteVideo"), $("webRecBtn"), "LinkerScreen");
$("webPrivacyToggleBtn").onclick = () => {
  sendCommand("set_privacy", { enabled: !webHostPrivacyOn }, true);
  showToast(!webHostPrivacyOn ? "🙈 相手スマホのプライバシー隠しをONにしました" : "👁️ プライバシー隠しを解除しました");
};

$("rtcViewOnly").onchange = (e) => { webViewOnly = (e.target.value === "view"); saveWebDevicePrefs(); refreshWebCallUi(); };
$("rtcPriority").onchange = () => saveWebDevicePrefs();
$("rtcRes").onchange = () => saveWebDevicePrefs();
$("rtcFps").onchange = () => saveWebDevicePrefs();
$("camFacingSelect").onchange = (e) => { liveCamFacing = e.target.value; saveWebDevicePrefs(); };
$("camFlashCheck").onchange = () => saveWebDevicePrefs();
$("recSecSelect").onchange = () => saveWebDevicePrefs();

$("webBgmToggle").onclick = () => {
  unlockIosAudioInGesture(); webBgmOn = !webBgmOn; saveWebDevicePrefs();
  sendRtcControl({ type: "bgm_pref", enabled: webBgmOn }, null, {}); refreshWebCallUi();
};
$("webMicToggle").onclick = async () => {
  unlockIosAudioInGesture();
  if (!webMicOn) { try { await acquireWebMicInGesture(); webMicOn = true; } catch (e) { return showToast("マイク許可エラー: " + e.message); } }
  else { webMicOn = false; if (webMicTrack) { try { webMicTrack.stop(); } catch {} webMicTrack = null; } }
  saveWebDevicePrefs(); refreshWebCallUi();
  if (rtcPc && activeSessionMode !== "camera_live") startRtcSession(activeSessionMode);
};
$("webCamToggle").onclick = async () => {
  unlockIosAudioInGesture();
  if (!webCamOn) {
    try { await acquireWebCamInGesture(); webCamOn = true; } catch (e) { return showToast("カメラ許可エラー: " + e.message); }
    if (activeSessionMode === "voice_call") activeSessionMode = "video_call";
  } else {
    webCamOn = false;
    if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
    if (webCamSender) try { await webCamSender.replaceTrack(null); } catch {}
    sendRtcControl({ type: "viewer_cam", enabled: false }, null, {});
  }
  saveWebDevicePrefs(); refreshWebCallUi();
  if (rtcPc && webCamOn && activeSessionMode !== "camera_live") startRtcSession(activeSessionMode);
};
$("webCamFlipBtn").onclick = async () => {
  webCamFacing = (webCamFacing === "user") ? "environment" : "user"; saveWebDevicePrefs();
  if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
  try {
    const nt = await acquireWebCamInGesture();
    if (webCamSender && nt) await webCamSender.replaceTrack(nt);
    if (nt) $("myCamVideo").srcObject = new MediaStream([nt]);
    refreshWebCallUi();
  } catch (e) { showToast("カメラ切替失敗: " + e.message); }
};

// ===== 画面共有横の常時表示操作パネル =====
document.querySelectorAll(".nav-btn").forEach((b) => {
  b.onclick = () => { sendRtcControl({ type: "nav", action: b.dataset.key }, "remote_nav", { action: b.dataset.key }); showToast(`操作送信: ${b.textContent}`); };
});
$("webRemoteVolDownBtn").onclick = () => { sendRtcControl({ type: "vol_adjust", stream: "media", dir: "down" }, "adjust_volume", { stream: "media", dir: "down" }); showToast("🔉 音量-"); };
$("webRemoteVolUpBtn").onclick = () => { sendRtcControl({ type: "vol_adjust", stream: "media", dir: "up" }, "adjust_volume", { stream: "media", dir: "up" }); showToast("🔊 音量+"); };
$("webNavWake").onclick = () => { sendRtcControl({ type: "wake" }, "wake_screen", {}); showToast("画面点灯コマンド送信"); };
$("remoteTextBtn").onclick = () => {
  const text = $("remoteTextInput").value;
  if (!text) return showToast("送信する文字を入力してください");
  if (!webHostAllowsRemote) return showToast("相手スマホの遠隔タッチ許可がOFFです");
  if (rtcCtrlDc && rtcCtrlDc.readyState === "open") rtcCtrlDc.send(JSON.stringify({ type: "text", text }));
  else sendCommand("remote_text", { text }, true);
  $("remoteTextInput").value = ""; showToast("⌨️ 入力欄へ送信しました");
};
$("remoteTextInput").onkeydown = (e) => { if (e.key === "Enter") $("remoteTextBtn").click(); };
$("remotePasteBtn").onclick = async () => {
  try {
    const clip = await navigator.clipboard.readText();
    if (!clip) return showToast("クリップボードが空です");
    $("remoteTextInput").value = clip; $("remoteTextInput").focus(); showToast("📥 貼り付けました");
  } catch { showToast("クリップボード読み取りが許可されていません"); }
};
$("remoteOpenUrlBtn").onclick = () => {
  let u = $("remoteTextInput").value.trim();
  if (!u) return showToast("開くURLを入力してください");
  if (!/^https?:\/\//i.test(u)) u = "https://" + u;
  sendCommand("open_url", { url: u }, true);
  $("remoteTextInput").value = ""; showToast("🌐 URLを開きました");
};
$("remoteSendClipBtn").onclick = () => {
  const text = $("remoteTextInput").value;
  if (!text) return showToast("送る文字を入力してください");
  sendCommand("set_clipboard", { text }, true);
  $("remoteTextInput").value = ""; showToast("📋 相手クリップボードへ送信しました");
};
$("remoteSendToastBtn").onclick = () => {
  sendCommand("toast_vibrate", { text: $("remoteTextInput").value.trim() || "LinkerDroid!" }, true);
  $("remoteTextInput").value = ""; showToast("💬 合図を送信しました");
};
$("remoteSendTtsBtn").onclick = () => {
  const text = $("remoteTextInput").value.trim();
  if (!text) return showToast("読み上げる言葉を入力してください");
  sendCommand("speak_text", { text }, true);
  $("remoteTextInput").value = ""; showToast("🗣️ 読み上げを送信しました");
};
$("remoteMediaPrevBtn").onclick = () => sendCommand("media_control", { action: "prev" }, true);
$("remoteMediaPlayBtn").onclick = () => sendCommand("media_control", { action: "play_pause" }, true);
$("remoteMediaNextBtn").onclick = () => sendCommand("media_control", { action: "next" }, true);

function getVideoPointerRatio(vEl, ev) {
  const r = vEl.getBoundingClientRect();
  const vw = vEl.videoWidth || r.width, vh = vEl.videoHeight || r.height;
  const va = vw / vh, ba = r.width / r.height;
  let dw, dh, lx, ty;
  if (va > ba) { dw = r.width; dh = r.width / va; lx = 0; ty = (r.height - dh) / 2; }
  else { dh = r.height; dw = r.height * va; ty = 0; lx = (r.width - dw) / 2; }
  return {
    x: Math.max(0, Math.min(1, (ev.clientX - r.left - lx) / dw)),
    y: Math.max(0, Math.min(1, (ev.clientY - r.top - ty) / dh)),
    cx: ev.clientX, cy: ev.clientY, t: Date.now()
  };
}

const rv = $("remoteVideo");
let vd = null;
rv.addEventListener("pointerdown", (e) => { vd = getVideoPointerRatio(rv, e); });
rv.addEventListener("pointerup", (e) => {
  if (!vd) return;
  const vu = getVideoPointerRatio(rv, e);
  const usePointer = webPointerOn || webViewOnly || !webHostAllowsRemote;
  if (usePointer) {
    const lbl = getMyViewerName();
    showPointerOnStage(rv, $("remotePointerDot"), $("remotePointerLabel"), vu.x, vu.y, lbl);
    sendRtcControl({ type: "pointer", x: vu.x, y: vu.y, label: lbl }, "remote_pointer", { x: vu.x, y: vu.y, label: lbl });
  } else if (Math.hypot(vu.cx - vd.cx, vu.cy - vd.cy) < 14) {
    sendRtcControl({ type: "tap", x: vu.x, y: vu.y }, "remote_tap", { x: vu.x, y: vu.y });
  } else {
    const dur = Math.min(900, Math.max(80, vu.t - vd.t));
    sendRtcControl({ type: "swipe", x1: vd.x, y1: vd.y, x2: vu.x, y2: vu.y, duration: dur }, "remote_swipe", { x1: vd.x, y1: vd.y, x2: vu.x, y2: vu.y, duration: dur });
  }
  vd = null;
});

// ===== ダッシュボード音量・通知・アプリ遠隔起動・その他 =====
const lockVol = () => { volLockUntil = Date.now() + 2500; };
$("volMediaRange").oninput = (e) => { lockVol(); $("volMediaVal").textContent = e.target.value; };
$("volMediaRange").onchange = (e) => { lockVol(); $("volMediaVal").textContent = e.target.value; sendCommand("set_volume", { stream: "media", level: Number(e.target.value) }); };
$("volRingRange").oninput = (e) => { lockVol(); $("volRingVal").textContent = e.target.value; };
$("volRingRange").onchange = (e) => { lockVol(); $("volRingVal").textContent = e.target.value; sendCommand("set_volume", { stream: "ring", level: Number(e.target.value) }); };
const stepVol = (stream, delta, rEl, vEl) => {
  lockVol();
  const cur = Number(rEl.value || 0), mx = Number(rEl.max || 15);
  const next = delta === "mute" ? 0 : Math.max(0, Math.min(mx, cur + delta));
  rEl.value = next; vEl.textContent = next;
  sendCommand("set_volume", { stream, level: next });
};
$("volMediaDownBtn").onclick = () => stepVol("media", -1, $("volMediaRange"), $("volMediaVal"));
$("volMediaUpBtn").onclick = () => stepVol("media", +1, $("volMediaRange"), $("volMediaVal"));
$("volMediaMuteBtn").onclick = () => stepVol("media", "mute", $("volMediaRange"), $("volMediaVal"));
$("volRingDownBtn").onclick = () => stepVol("ring", -1, $("volRingRange"), $("volRingVal"));
$("volRingUpBtn").onclick = () => stepVol("ring", +1, $("volRingRange"), $("volRingVal"));

$("refreshBtn").onclick = () => sendCommand("refresh_status");
$("findStartBtn").onclick = () => sendCommand("find_device_start");
$("findStopBtn").onclick = () => sendCommand("find_device_stop");
$("sendToastBtn").onclick = () => { sendCommand("toast_vibrate", { text: $("toastMsgInput").value.trim() || "LinkerDroid!" }); $("toastMsgInput").value = ""; };
$("openUrlBtn").onclick = () => {
  let u = $("remoteUrlInput").value.trim();
  if (u) { if (!/^https?:\/\//i.test(u)) u = "https://" + u; sendCommand("open_url", { url: u }); $("remoteUrlInput").value = ""; }
};
$("mediaPrevBtn").onclick = () => sendCommand("media_control", { action: "prev" });
$("mediaPlayBtn").onclick = () => sendCommand("media_control", { action: "play_pause" });
$("mediaNextBtn").onclick = () => sendCommand("media_control", { action: "next" });
$("camSnapBtn").onclick = () => sendCommand("camera_snap", { facing: $("camFacingSelect").value, flash: $("camFlashCheck").checked });
$("ttsSendBtn").onclick = () => { const t = $("ttsInput").value.trim(); if (t) { sendCommand("speak_text", { text: t }); $("ttsInput").value = ""; } };
$("recStartBtn").onclick = () => sendCommand("record_audio", { seconds: Number($("recSecSelect").value) || 5 });
$("syncAppsBtn").onclick = () => sendCommand("sync_apps");

function renderNotifs() {
  const kw = $("notifSearchInput").value.trim().toLowerCase();
  const bar = $("mutedAppsBar"); bar.innerHTML = "";
  mutedPkgs.forEach((pkg) => {
    const b = document.createElement("button"); b.className = "sm"; b.textContent = `🔇 ${pkg} ×`;
    b.onclick = () => { mutedPkgs.delete(pkg); localStorage.setItem("ld_muted_pkgs", JSON.stringify([...mutedPkgs])); renderNotifs(); };
    bar.appendChild(b);
  });
  const list = $("notifList"); list.innerHTML = "";
  allNotifs.filter((n) => !mutedPkgs.has(n.packageName) && (!kw || `${n.appName} ${n.title} ${n.text}`.toLowerCase().includes(kw)))
    .forEach((n) => {
      const div = document.createElement("div"); div.className = "item";
      const time = n.createdAt?.toDate ? n.createdAt.toDate().toLocaleString("ja-JP") : "";
      div.innerHTML = `<div class="item-meta"><span><strong>${escapeHtml(n.appName)}</strong> (${escapeHtml(n.deviceName)})</span><span>${time}</span></div><div style="font-weight:700">${escapeHtml(n.title)}</div><div class="muted">${escapeHtml(n.text)}</div><div class="row mt"><button class="sm mute-btn">🔇 ミュート</button></div>`;
      div.querySelector(".mute-btn").onclick = () => { if (n.packageName) { mutedPkgs.add(n.packageName); localStorage.setItem("ld_muted_pkgs", JSON.stringify([...mutedPkgs])); renderNotifs(); } };
      list.appendChild(div);
    });
}
$("notifSearchInput").oninput = renderNotifs;
$("enableBrowserNotifBtn").onclick = async () => { const p = await Notification.requestPermission(); showToast(p === "granted" ? "ONにしました" : "拒否されました"); };
$("clearNotifBtn").onclick = async () => { if (!confirm("通知履歴を削除しますか？")) return; const s = await getDocs(collection(db, "users", currentUser.uid, "notifications")); for (const d of s.docs) await deleteDoc(d.ref); };
$("saveBatAlertBtn").onclick = async () => { await setDoc(doc(db, "users", currentUser.uid, "settings", "alerts"), { batLow: Number($("batLowInput").value) || 20, batHigh: Number($("batHighInput").value) || 80 }, { merge: true }); showToast("保存しました"); };

function renderApps() {
  const kw = $("appSearchInput").value.trim().toLowerCase();
  const list = $("appList"); list.innerHTML = "";
  const d = getActiveDevice();
  const filtered = allApps.filter((a) => !kw || `${a.name} ${a.pkg}`.toLowerCase().includes(kw));
  if (!filtered.length) { list.innerHTML = `<div class="muted">「🔄 一覧を取得」を押してください。</div>`; return; }
  filtered.forEach((a) => {
    const div = document.createElement("div"); div.className = "item";
    const apkUrl = d?.localIp ? `http://${d.localIp}:${d.serverPort || 8080}/api/apk?pkg=${encodeURIComponent(a.pkg)}&token=${encodeURIComponent(d.serverToken || "")}` : "";
    div.innerHTML = `<div class="row" style="justify-content:space-between"><div><strong>${escapeHtml(a.name)}</strong> <span class="badge">v${escapeHtml(a.ver)}</span><div class="muted">${escapeHtml(a.pkg)} (${a.sizeMb} MB)</div></div><div class="row"><button class="sm success launch-app-btn">▶ 起動</button>${apkUrl ? `<a href="${apkUrl}" target="_blank"><button class="sm primary">⬇ APK</button></a>` : ""}</div></div>`;
    div.querySelector(".launch-app-btn").onclick = () => { sendCommand("launch_app", { pkg: a.pkg }, true); showToast(`🚀 ${a.name} の起動を送信しました`); };
    list.appendChild(div);
  });
}
$("appSearchInput").oninput = renderApps;

$("clipSendBtn").onclick = async () => { const t = $("clipInput").value; if (!t.trim()) return; await addDoc(collection(db, "users", currentUser.uid, "clipboard"), { text: t, source: getMyViewerName(), createdAt: serverTimestamp() }); if (getActiveDevice()) sendCommand("set_clipboard", { text: t }, true); $("clipInput").value = ""; };
$("clipReadBrowserBtn").onclick = async () => { try { $("clipInput").value = await navigator.clipboard.readText(); } catch {} };
$("tlSendBtn").onclick = async () => { const t = $("tlInput").value.trim(); if (!t) return; await addDoc(collection(db, "users", currentUser.uid, "timeline"), { text: t, sender: getMyViewerName(), createdAt: serverTimestamp() }); $("tlInput").value = ""; };
async function uploadSmallFile(inp) {
  const f = inp.files?.[0]; if (!f) return;
  if (f.size > 520 * 1024) return showToast("500KB超はLANファイルサーバーを使ってください");
  const r = new FileReader(); r.onload = async () => { await addDoc(collection(db, "users", currentUser.uid, "timeline"), { text: "", fileName: f.name, fileType: f.type, fileData: r.result, sender: getMyViewerName(), createdAt: serverTimestamp() }); inp.value = ""; showToast("送信しました"); };
  r.readAsDataURL(f);
}
$("tlFileBtn").onclick = () => uploadSmallFile($("tlFileInput"));
$("quickFileSendBtn").onclick = () => uploadSmallFile($("quickFileInput"));

async function checkLatestRelease() {
  try {
    const res = await fetch(REPO_API); const data = await res.json();
    const apk = (data.assets || []).find((a) => a.name.endsWith(".apk"));
    $("releaseInfo").textContent = `最新リリース: ${data.tag_name}`;
    if (apk) $("downloadApkBtn").href = apk.browser_download_url;
  } catch { $("releaseInfo").textContent = "取得待ち"; }
}
$("checkReleaseBtn").onclick = checkLatestRelease;

$("resetDataBtn").onclick = async () => {
  if ($("resetConfirmInput").value.trim() !== "RESET" || !confirm("削除しますか？")) return;
  for (const c of ["clipboard", "timeline", "notifications", "camera_snaps", "devices"]) {
    const s = await getDocs(collection(db, "users", currentUser.uid, c));
    for (const d of s.docs) await deleteDoc(d.ref);
  }
  $("resetConfirmInput").value = ""; showToast("リセットしました");
};

window.addEventListener("beforeunload", () => {
  publishWebSession(false);
  stopRtcSession(true, false);
});
refreshWebCallUi();
