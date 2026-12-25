import { initializeApp } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-app.js";
import {
  getAuth, onAuthStateChanged, signInWithEmailAndPassword, createUserWithEmailAndPassword,
  signInWithPopup, signInWithRedirect, getRedirectResult, GoogleAuthProvider, signOut
} from "https://www.gstatic.com/firebasejs/10.12.2/firebase-auth.js";
import {
  getFirestore, collection, doc, setDoc, addDoc, deleteDoc, getDocs, getDoc,
  onSnapshot, query, orderBy, limit, serverTimestamp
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
  caches.keys().then((ks) => ks.forEach((k) => { if (k !== "linkerdroid-web-v1.6.6-ui3") caches.delete(k); })).catch(() => {});
}
if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("./sw.js?v=1.6.6&ui=3").then((reg) => {
    try { reg.update(); } catch {}
  }).catch(() => {});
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
function detectViewerLabel() {
  const ua = navigator.userAgent || "";
  if (/iPhone/i.test(ua)) return "iPhone (Safari)";
  if (/iPad/i.test(ua)) return "iPad (Safari)";
  if (/Android/i.test(ua)) return "Android Web";
  return "PC Web";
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

let currentUser = null;
let devices = [];
let unlockedDeviceId = null;
let unlockedPassHash = "";
let sharedAccessPassHash = "";
let sharedAdminPassHash = "";
let sharedNotice = "";
let sharedLatestVersion = "1.6.6";
let defaultAccessPassHash = "";
hashAccessPass(DEFAULT_ACCESS_PASS).then((h) => { defaultAccessPassHash = h; }).catch(() => {});
let pendingGateDevice = null;

let unsubs = [];
let deviceUnsubs = [];
let allNotifs = [];
let allApps = [];
let mutedPkgs = new Set(JSON.parse(localStorage.getItem("ld_muted_pkgs") || "[]"));
let lastNotifId = null;
let systemConfigCache = { notice: "", latestVersion: "1.6.6", adminPassHash: "" };
let adminUnlocked = false;
let volLockUntil = 0;

// WebRTC 状態
let rtcPc = null, rtcCtrlDc = null, rtcBgmDc = null;
let rtcUnsubs = [], statsTimer = null;
let prevBytes = 0, prevStatsTs = 0;
let activeSessionId = "", activeSessionMode = "screen";
let webBgmOn = true, webMicOn = false, webCamOn = false;
let webCamFacing = "user", liveCamFacing = "back";
let webViewOnly = false, webHostAllowsRemote = true;
let webHostNeedsVoice = false, webHostNeedsCam = false;
let webAudioCtx = null, webNextPlayTime = 0;
let webMicTrack = null, webCamTrack = null, webCamSender = null, webMicSender = null;

function isOnline(d) {
  if (!d || !d.online) return false;
  const ts = d.lastSeen?.toMillis ? d.lastSeen.toMillis() : 0;
  return (Date.now() - ts) < 95000;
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

// ===== ログイン処理 =====
getRedirectResult(auth).catch((e) => {
  if (e?.message) $("authError").textContent = "Googleログイン失敗: " + e.message;
});
$("googleLoginBtn").onclick = async () => {
  $("authError").textContent = "";
  try {
    await signInWithPopup(auth, googleProvider);
  } catch (e) {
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

function clearAllUnsubs() {
  unsubs.forEach((f) => { try { f && f(); } catch {} }); unsubs = [];
  deviceUnsubs.forEach((f) => { try { f && f(); } catch {} }); deviceUnsubs = [];
  stopRtcSession(true, true);
}
const doLogout = async () => {
  clearAllUnsubs();
  unlockedDeviceId = null; unlockedPassHash = ""; adminUnlocked = false;
  await signOut(auth);
  showToast("ログアウトしました");
};
$("logoutTopBtn").onclick = doLogout;
$("switchAccountBtn").onclick = doLogout;

onAuthStateChanged(auth, (user) => {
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
  updateGateVsWorkspace();
  subscribeBase(user.uid);
  checkLatestRelease();
});

// ===== 機種選択ゲート・パスワード認証・スマホ毎設定保存 =====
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
    const data = {
      rtcViewOnly: $("rtcViewOnly").value || "control",
      rtcPriority: $("rtcPriority").value || "smooth",
      rtcRes: $("rtcRes").value || "720",
      rtcFps: $("rtcFps").value || "60",
      webBgmOn, webMicOn, webCamOn, webCamFacing,
      camFacing: $("camFacingSelect").value || liveCamFacing || "back",
      camFlash: !!$("camFlashCheck").checked,
      recSec: $("recSecSelect").value || "5",
      lastTab: activeTabBtn?.dataset?.tab || "dashboard"
    };
    localStorage.setItem(devPrefKey(devId), JSON.stringify(data));
  } catch {}
}

function logAccessToDevice(deviceId, action, status = "start", extra = {}) {
  if (!currentUser || !deviceId) return;
  addDoc(collection(db, "users", currentUser.uid, "devices", deviceId, "access_logs"), {
    viewerName: detectViewerLabel(),
    action,
    status,
    ...extra,
    createdAt: serverTimestamp()
  }).catch(() => {});
}

function logAdminAuthResult(ok) {
  if (!currentUser) return;
  const targets = unlockedDeviceId ? [unlockedDeviceId] : devices.map((d) => d.id);
  targets.forEach((id) => {
    logAccessToDevice(
      id,
      ok ? "🛡️ 管理者パスワード認証 成功" : "🛡️ 管理者パスワード認証 失敗",
      ok ? "auth_success" : "auth_failed",
      { authType: "admin", authSuccess: !!ok }
    );
  });
}

function updateGateVsWorkspace() {
  const d = getActiveDevice();
  $("deviceGateCard").classList.toggle("hidden", !!d);
  $("workspaceView").classList.toggle("hidden", !d);
  if (d) {
    $("activeDeviceTitle").textContent = `${isOnline(d) ? "🟢" : "⚪"} ${d.name || d.model}`;
    $("activeDeviceSub").textContent = `🔋 ${d.battery ?? "--"}% ・ ${d.accessPassEnabled ? "🔒パス保護ON" : "🔓パスなし"} ・ v${d.appVersion || "1.6.6"}`;
  }
}

function lockWorkspace(reason) {
  const prevId = unlockedDeviceId;
  if (prevId) logAccessToDevice(prevId, "🔒 アクセス終了", "end");
  stopRtcSession(true, true);
  stopWebLocalTracks();
  deviceUnsubs.forEach((f) => { try { f && f(); } catch {} }); deviceUnsubs = [];
  unlockedDeviceId = null;
  unlockedPassHash = "";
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
    const lockBadge = d.accessPassEnabled ? `<span class="badge" style="color:var(--warn)">🔒 パスワード保護</span>` : `<span class="badge">🔓 パスなし</span>`;
    const shareBadge = d.screenSharing ? `<span class="badge" style="color:var(--success)">🖥️ 共有ON</span>` : "";
    const viewBadge = d.isBeingViewed ? `<span class="badge" style="color:var(--danger)">🔴 ${d.activeViewerCount > 1 ? d.activeViewerCount + "人閲覧中" : "アクセス中"}</span>` : "";
    card.innerHTML = `
      <div style="font-weight:800;font-size:1rem"><span class="dot ${isOnline(d) ? "online" : ""}"></span>${escapeHtml(d.name || d.model)}</div>
      <div class="muted mt">🔋 ${d.battery ?? "--"}% ・ v${escapeHtml(d.appVersion || "1.0")} ・ ${isOnline(d) ? "オンライン" : "オフライン"}</div>
      <div class="row mt">${lockBadge}${shareBadge}${viewBadge}</div>
    `;
    card.onclick = () => attemptUnlockDevice(d);
    box.appendChild(card);
  });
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
  const plain = $("passModalInput").value.trim();
  const h = await hashAccessPass(plain);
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
  subscribeSelectedDevice(currentUser.uid, d.id);
  updateGateVsWorkspace();
  renderDashboard();
}

// ===== 管理者パネル =====
$("openAdminBtn").onclick = () => {
  $("adminAuthErr").textContent = "";
  $("adminPassInput").value = "";
  $("adminModal").classList.remove("hidden");
  $("adminAuthBox").classList.toggle("hidden", adminUnlocked);
  $("adminBodyBox").classList.toggle("hidden", !adminUnlocked);
  if (adminUnlocked) fillAdminFields();
};
$("adminCloseBtn").onclick = () => $("adminModal").classList.add("hidden");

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
    adminUnlocked = true;
    $("adminAuthBox").classList.add("hidden");
    $("adminBodyBox").classList.remove("hidden");
    fillAdminFields();
    showToast("🛡️ 管理者パネルを開きました");
  } else {
    logAdminAuthResult(false);
    $("adminAuthErr").textContent = "❌ 管理者パスワードが違います";
  }
};
$("adminPassInput").onkeydown = (e) => { if (e.key === "Enter") $("adminUnlockBtn").click(); };

function fillAdminFields() {
  $("adminNoticeInput").value = sharedNotice || systemConfigCache.notice || "";
  $("adminVersionInput").value = sharedLatestVersion || systemConfigCache.latestVersion || "1.6.6";
  $("adminNewAccessPassInput").value = "";
  $("adminNewPassInput").value = "";
  renderAdminDevices();
}

async function clearDeviceAccessLogsAdmin(deviceId, label) {
  if (!adminUnlocked || !currentUser) return showToast("管理者認証が必要です");
  if (!confirm(`「${label}」のアクセス履歴をすべて消去しますか？`)) return;
  const s = await getDocs(collection(db, "users", currentUser.uid, "devices", deviceId, "access_logs"));
  for (const docSnap of s.docs) await deleteDoc(docSnap.ref);
  showToast(`✅ ${label} のアクセス履歴を消去しました`);
}

function renderAdminDevices() {
  const box = $("adminDeviceList");
  if (!box) return;
  box.innerHTML = "";
  devices.forEach((d) => {
    const div = document.createElement("div");
    div.className = "item";
    div.innerHTML = `<div class="row" style="justify-content:space-between"><div><strong>${escapeHtml(d.name || d.id)}</strong><div class="muted">${isOnline(d) ? "🟢オンライン" : "⚪オフライン"} / 🔋${d.battery ?? "--"}% / ${d.accessPassEnabled ? "🔒パスON" : "🔓パスOFF"} / v${escapeHtml(d.appVersion || "1.0")}</div></div><button class="sm danger del-dev-logs">🗑️ 履歴消去</button></div>`;
    div.querySelector(".del-dev-logs").onclick = () => clearDeviceAccessLogsAdmin(d.id, d.name || d.id);
    box.appendChild(div);
  });
}

$("adminClearAllLogsBtn").onclick = async () => {
  if (!adminUnlocked || !currentUser) return showToast("管理者認証が必要です");
  if (!devices.length) return showToast("登録端末がありません");
  if (!confirm(`全端末 (${devices.length}台) のアクセス履歴をすべて消去しますか？`)) return;
  for (const d of devices) {
    const s = await getDocs(collection(db, "users", currentUser.uid, "devices", d.id, "access_logs"));
    for (const docSnap of s.docs) await deleteDoc(docSnap.ref);
  }
  showToast("✅ 全端末のアクセス履歴を消去しました");
};

$("adminSaveBtn").onclick = async () => {
  if (!currentUser) return showToast("ログインしてください");
  try {
    const noticeVal = $("adminNoticeInput").value.trim();
    const verVal = $("adminVersionInput").value.trim() || "1.6.6";
    const secPayload = { notice: noticeVal, latestVersion: verVal, updatedAt: serverTimestamp() };
    const np = $("adminNewPassInput").value.trim();
    if (np) {
      const admHash = await hashAdminPass(np);
      secPayload.adminPassHash = admHash;
      sharedAdminPassHash = admHash;
    }
    const nap = $("adminNewAccessPassInput").value.trim();
    if (nap) {
      const accHash = await hashAccessPass(nap);
      secPayload.accessPassHash = accHash;
      sharedAccessPassHash = accHash;
    }
    await setDoc(doc(db, "users", currentUser.uid, "settings", "security"), secPayload, { merge: true });
    sharedNotice = noticeVal;
    sharedLatestVersion = verVal;
    $("announceBanner").classList.toggle("hidden", !sharedNotice);
    $("announceText").textContent = sharedNotice;
    $("adminNewAccessPassInput").value = "";
    $("adminNewPassInput").value = "";
    showToast("💾 管理者設定を保存しました（全端末に反映）");
  } catch (e) {
    showToast("❌ 保存エラー: " + e.message);
  }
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
      const list = $("accessLogList");
      list.innerHTML = "";
      if (snap.empty) {
        list.innerHTML = `<div class="muted">アクセス履歴はまだありません。</div>`;
        return;
      }
      snap.forEach((docSnap) => {
        const l = docSnap.data();
        const div = document.createElement("div");
        div.className = "item";
        const time = l.createdAt?.toDate ? l.createdAt.toDate().toLocaleString("ja-JP") : "たった今";
        const isFail = (l.authSuccess === false || l.status === "denied" || l.status === "auth_failed");
        const isOk = (l.authSuccess === true || l.status === "auth_success");
        const color = isFail ? "var(--danger)" : isOk ? "var(--success)" : l.status === "start" ? "var(--accent)" : "var(--muted)";
        const authBadge = isOk
          ? `<span class="badge" style="color:var(--success);border-color:var(--success)">✅ パス成功</span>`
          : isFail
            ? `<span class="badge" style="color:var(--danger);border-color:var(--danger)">❌ パス失敗</span>`
            : "";
        div.innerHTML = `<div class="item-meta"><strong>${escapeHtml(l.viewerName || "別端末")}</strong><span>${time}</span></div><div class="row" style="justify-content:space-between"><span style="color:${color};font-weight:700">${escapeHtml(l.action || "アクセス")}</span>${authBadge}</div>`;
        list.appendChild(div);
      });
    },
    (err) => showWebError("履歴の読み込み失敗: " + err.message)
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
      sharedLatestVersion = s.latestVersion || "1.6.6";
    } else {
      sharedAccessPassHash = "";
      sharedAdminPassHash = "";
    }
    const bannerTxt = sharedNotice || systemConfigCache.notice || "";
    $("announceBanner").classList.toggle("hidden", !bannerTxt);
    $("announceText").textContent = bannerTxt;
    if (unlockedDeviceId) getActiveDevice();
  }, () => {}));

  unsubs.push(onSnapshot(doc(db, "users", uid, "settings", "alerts"), (snap) => {
    if (snap.exists()) {
      $("batLowInput").value = snap.data().batLow ?? 20;
      $("batHighInput").value = snap.data().batHigh ?? 80;
    }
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
    + `<div>🔒 パス保護: ${d.accessPassEnabled ? "🟢ON" : "⚪OFF"} / 🖥️ 画面共有: ${d.screenSharing ? "🟢ON" : "⚪OFF"}</div>`
    + `<div>👆 遠隔タッチ: ${ok(remoteOk)} / 相手許可SW: ${d.hostAllowRemote === false ? "⚪OFF" : "🟢ON"}</div>`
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
  const fullPayload = { ...payload, viewerName: detectViewerLabel() };
  if (unlockedPassHash) fullPayload.passHash = unlockedPassHash;
  await addDoc(collection(db, "users", currentUser.uid, "devices", d.id, "commands"), {
    type, payload: fullPayload, status: "pending", createdAt: serverTimestamp()
  });
  if (!silent) showToast("送信しました！");
}

// ===== WebRTC 共通エンジン（モード上書きバグ修正済み） =====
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
  if (!webBgmOn || activeSessionMode !== "screen" || !arrayBuf || arrayBuf.byteLength < 2) return;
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
  const isCall = (activeSessionMode === "voice_call" || activeSessionMode === "video_call");
  $("webRemoteControlArea").classList.toggle("hidden", isCall || webViewOnly || !webHostAllowsRemote);

  const myCam = $("myCamVideo");
  const showMyCam = webCamTrack && webCamTrack.readyState === "live" && (webCamOn || activeSessionMode === "video_call");
  if (showMyCam) {
    if (!myCam.srcObject) myCam.srcObject = new MediaStream([webCamTrack]);
    myCam.classList.remove("hidden");
    myCam.play().catch(() => {});
  } else {
    myCam.srcObject = null;
    myCam.classList.add("hidden");
  }
}

function sendRtcControl(dcObj, fsType, fsPayload) {
  const isCall = (activeSessionMode === "voice_call" || activeSessionMode === "video_call" || activeSessionMode === "camera_live");
  if ((isCall || webViewOnly || !webHostAllowsRemote) && ["tap", "swipe", "nav", "text"].includes(dcObj?.type)) return;
  if (rtcCtrlDc && rtcCtrlDc.readyState === "open") {
    rtcCtrlDc.send(JSON.stringify(dcObj));
    return;
  }
  if (fsType) sendCommand(fsType, fsPayload, true);
}

function stopRtcSession(sendBye = false, resetMode = true) {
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

  if (resetMode) {
    activeSessionMode = "screen";
    refreshWebCallUi();
  }
}

async function startRtcSession(mode, opts = {}) {
  // ★先に旧セッションだけを止め、その後で新しいモードを設定する（上書きバグ解消）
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
    iceServers: [
      { urls: "stun:stun.l.google.com:19302" },
      { urls: "stun:stun1.l.google.com:19302" },
      { urls: "stun:stun2.l.google.com:19302" }
    ]
  });
  rtcPc = pc;

  if (!isCall) pc.addTransceiver("video", { direction: "recvonly" });

  if (wantCam) {
    if (effCamOn && webCamTrack && webCamTrack.readyState === "live") {
      webCamSender = pc.addTrack(webCamTrack, new MediaStream([webCamTrack]));
    } else {
      webCamSender = pc.addTransceiver("video", { direction: "recvonly" }).sender;
    }
  }
  if (wantVoice) {
    if (effMicOn && webMicTrack && webMicTrack.readyState === "live") {
      webMicSender = pc.addTrack(webMicTrack, new MediaStream([webMicTrack]));
    } else {
      webMicSender = pc.addTransceiver("audio", { direction: "recvonly" }).sender;
    }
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
      addDoc(collection(sessionRef, "viewerCandidates"), {
        sdpMid: ev.candidate.sdpMid, sdpMLineIndex: ev.candidate.sdpMLineIndex, candidate: ev.candidate.candidate
      }).catch(() => {});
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
          const hudText = `${isCamLive ? "📷" : mode === "video_call" ? "📹" : ((effViewOnly || !webHostAllowsRemote) ? "👀" : "🎮")} ${best.frameWidth}x${best.frameHeight} | ${Math.round(best.framesPerSecond || 0)}fps | ${mbps.toFixed(1)}Mbps`;
          if (isCamLive) $("liveCamHud").textContent = hudText;
          else $("rtcHud").textContent = hudText;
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
    sessionId,
    priority: $("rtcPriority").value,
    shortSide: Number($("rtcRes").value),
    fps: Number($("rtcFps").value),
    wantBgm: !isCall && !isCamLive && webBgmOn,
    wantVoice,
    sessionMode: mode,
    viewOnly: effViewOnly,
    camFacing: liveCamFacing
  }, true);

  let applied = false;
  rtcUnsubs.push(onSnapshot(sessionRef, async (snap) => {
    if (!snap.exists()) return;
    const data = snap.data();
    if (data.status === "auth_failed") {
      lockWorkspace("🔒 アクセスパスワードが違います。再認証してください。");
      return;
    }
    if (data.status === "ended_by_host") {
      showToast("⛔ 相手側で接続が終了されました");
      stopRtcSession(false, true); stopWebLocalTracks(); activeSessionId = "";
      return;
    }
    if (data.status === "screen_share_off") {
      $("rtcHud").textContent = "⚪ 相手の画面共有がOFFです";
      return;
    }
    if (data.status === "error") {
      const msg = "🔴 相手エラー: " + (data.error || "不明");
      if (isCamLive) $("liveCamHud").textContent = msg; else $("rtcHud").textContent = msg;
      return;
    }
    if (!applied && data.answer?.sdp) {
      applied = true;
      await pc.setRemoteDescription(new RTCSessionDescription(data.answer));
    }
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

// ===== ライブカメラ操作 =====
$("liveCamStartBtn").onclick = () => {
  liveCamFacing = $("camFacingSelect").value;
  saveWebDevicePrefs();
  startRtcSession("camera_live");
};
$("liveCamFlipBtn").onclick = () => {
  liveCamFacing = (liveCamFacing === "back") ? "front" : "back";
  $("camFacingSelect").value = liveCamFacing;
  saveWebDevicePrefs();
  sendRtcControl({ type: "cam_flip" }, null, {});
  showToast(`🔄 カメラを切り替えました (${liveCamFacing === "front" ? "前面" : "背面"})`);
};
$("liveCamSnapBtn").onclick = async () => {
  const v = $("liveCamVideo");
  const d = getActiveDevice();
  if (!v || !v.videoWidth || !currentUser || !d) return showToast("映像の受信待ちです");
  const canvas = document.createElement("canvas");
  canvas.width = v.videoWidth;
  canvas.height = v.videoHeight;
  canvas.getContext("2d").drawImage(v, 0, 0, canvas.width, canvas.height);
  const dataUrl = canvas.toDataURL("image/jpeg", 0.78);
  await addDoc(collection(db, "users", currentUser.uid, "camera_snaps"), {
    facing: liveCamFacing,
    deviceName: d.name || d.model || "Android",
    imageData: dataUrl,
    createdAt: serverTimestamp()
  });
  showToast("📸 ライブ映像をシャッター保存しました！");
};
$("liveCamStopBtn").onclick = () => stopRtcSession(true, true);

// ===== 画面共有・通話・設定変更（変更即保存＆勝手な上書きなし） =====
document.querySelectorAll(".web-pre").forEach((btn) => {
  btn.onclick = () => {
    $("rtcPriority").value = btn.dataset.p;
    $("rtcRes").value = btn.dataset.r;
    $("rtcFps").value = btn.dataset.f;
    saveWebDevicePrefs();
    showToast(`プリセット選択: ${btn.textContent}`);
  };
});
$("webVoiceCallBtn").onclick = async () => {
  unlockIosAudioInGesture();
  webHostNeedsVoice = false; webHostNeedsCam = false;
  if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
  try { await acquireWebMicInGesture(); }
  catch (e) { return showToast("マイク許可が必要です: " + e.message); }
  startRtcSession("voice_call", { forceMic: true, forceCam: false });
};
$("webVideoCallBtn").onclick = async () => {
  unlockIosAudioInGesture();
  webHostNeedsVoice = false; webHostNeedsCam = false;
  try { await acquireWebMicInGesture(); }
  catch (e) { return showToast("マイク許可が必要です: " + e.message); }
  let callCamOk = false;
  try { await acquireWebCamInGesture(); callCamOk = true; }
  catch { showToast("カメラ許可なし（受信のみで開始）"); }
  startRtcSession("video_call", { forceMic: true, forceCam: callCamOk });
};
$("webRtcStartBtn").onclick = async () => {
  unlockIosAudioInGesture();
  saveWebDevicePrefs();
  webHostNeedsVoice = false; webHostNeedsCam = false;
  try {
    if (webMicOn) await acquireWebMicInGesture();
    if (webCamOn) await acquireWebCamInGesture();
  } catch (e) { showToast("マイク/カメラ許可が必要です: " + e.message); }
  startRtcSession("screen");
};
$("webRtcStopBtn").onclick = () => {
  stopRtcSession(true, true); stopWebLocalTracks(); refreshWebCallUi();
};
$("webFullscreenBtn").onclick = () => {
  const st = $("remoteStage");
  if (!document.fullscreenElement) (st.requestFullscreen || st.webkitRequestFullscreen)?.call(st);
  else (document.exitFullscreen || document.webkitExitFullscreen)?.call(document);
};
$("rtcViewOnly").onchange = (e) => { webViewOnly = (e.target.value === "view"); saveWebDevicePrefs(); refreshWebCallUi(); };
$("rtcPriority").onchange = () => saveWebDevicePrefs();
$("rtcRes").onchange = () => saveWebDevicePrefs();
$("rtcFps").onchange = () => saveWebDevicePrefs();
$("camFacingSelect").onchange = (e) => { liveCamFacing = e.target.value; saveWebDevicePrefs(); };
$("camFlashCheck").onchange = () => saveWebDevicePrefs();
$("recSecSelect").onchange = () => saveWebDevicePrefs();

$("webBgmToggle").onclick = () => {
  unlockIosAudioInGesture();
  webBgmOn = !webBgmOn;
  saveWebDevicePrefs();
  sendRtcControl({ type: "bgm_pref", enabled: webBgmOn }, null, {});
  refreshWebCallUi();
};
$("webMicToggle").onclick = async () => {
  unlockIosAudioInGesture();
  if (!webMicOn) {
    try { await acquireWebMicInGesture(); webMicOn = true; }
    catch (e) { return showToast("マイク許可エラー: " + e.message); }
  } else {
    webMicOn = false;
    if (webMicTrack) { try { webMicTrack.stop(); } catch {} webMicTrack = null; }
  }
  saveWebDevicePrefs();
  refreshWebCallUi();
  if (rtcPc && activeSessionMode !== "camera_live") startRtcSession(activeSessionMode);
};
$("webCamToggle").onclick = async () => {
  unlockIosAudioInGesture();
  if (!webCamOn) {
    try { await acquireWebCamInGesture(); webCamOn = true; }
    catch (e) { return showToast("カメラ許可エラー: " + e.message); }
    if (activeSessionMode === "voice_call") activeSessionMode = "video_call";
  } else {
    webCamOn = false;
    if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
    if (webCamSender) try { await webCamSender.replaceTrack(null); } catch {}
    sendRtcControl({ type: "viewer_cam", enabled: false }, null, {});
  }
  saveWebDevicePrefs();
  refreshWebCallUi();
  if (rtcPc && webCamOn && activeSessionMode !== "camera_live") startRtcSession(activeSessionMode);
};
$("webCamFlipBtn").onclick = async () => {
  webCamFacing = (webCamFacing === "user") ? "environment" : "user";
  saveWebDevicePrefs();
  if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
  try {
    const nt = await acquireWebCamInGesture();
    if (webCamSender && nt) await webCamSender.replaceTrack(nt);
    if (nt) $("myCamVideo").srcObject = new MediaStream([nt]);
    refreshWebCallUi();
  } catch (e) { showToast("カメラ切替失敗: " + e.message); }
};

// ===== 遠隔ナビ・音量・文字入力 =====
document.querySelectorAll(".nav-btn").forEach((b) => {
  b.onclick = () => { sendRtcControl({ type: "nav", action: b.dataset.key }, "remote_nav", { action: b.dataset.key }); showToast(`操作送信: ${b.textContent}`); };
});
$("webRemoteVolDownBtn").onclick = () => {
  sendRtcControl({ type: "vol_adjust", stream: "media", dir: "down" }, "adjust_volume", { stream: "media", dir: "down" });
  showToast("🔉 音量- を送信しました");
};
$("webRemoteVolUpBtn").onclick = () => {
  sendRtcControl({ type: "vol_adjust", stream: "media", dir: "up" }, "adjust_volume", { stream: "media", dir: "up" });
  showToast("🔊 音量+ を送信しました");
};
$("webNavWake").onclick = () => { sendRtcControl({ type: "wake" }, "wake_screen", {}); showToast("画面点灯コマンド送信"); };
$("remoteTextBtn").onclick = () => {
  const text = $("remoteTextInput").value;
  if (!text) return showToast("送信する文字を入力してください");
  if (!webHostAllowsRemote) return showToast("相手スマホの遠隔タッチ許可がOFFです");
  if (rtcCtrlDc && rtcCtrlDc.readyState === "open") {
    rtcCtrlDc.send(JSON.stringify({ type: "text", text }));
  } else {
    sendCommand("remote_text", { text }, true);
  }
  $("remoteTextInput").value = "";
  showToast("⌨️ 入力欄へ送信しました");
};
$("remoteTextInput").onkeydown = (e) => {
  if (e.key === "Enter") $("remoteTextBtn").click();
};
$("remotePasteBtn").onclick = async () => {
  try {
    const clip = await navigator.clipboard.readText();
    if (!clip) return showToast("クリップボードが空です");
    $("remoteTextInput").value = clip;
    $("remoteTextInput").focus();
    showToast("📥 貼り付けました");
  } catch {
    showToast("ブラウザのクリップボード読み取りが許可されていません");
  }
};
$("remoteOpenUrlBtn").onclick = () => {
  let u = $("remoteTextInput").value.trim();
  if (!u) return showToast("開くURLを入力してください");
  if (!/^https?:\/\//i.test(u)) u = "https://" + u;
  sendCommand("open_url", { url: u }, true);
  $("remoteTextInput").value = "";
  showToast("🌐 URLを開きました");
};
$("remoteSendClipBtn").onclick = () => {
  const text = $("remoteTextInput").value;
  if (!text) return showToast("送る文字を入力してください");
  sendCommand("set_clipboard", { text }, true);
  $("remoteTextInput").value = "";
  showToast("📋 相手クリップボードへ送信しました");
};
$("remoteSendToastBtn").onclick = () => {
  const text = $("remoteTextInput").value.trim() || "LinkerDroid!";
  sendCommand("toast_vibrate", { text }, true);
  $("remoteTextInput").value = "";
  showToast("💬 合図を送信しました");
};
$("remoteSendTtsBtn").onclick = () => {
  const text = $("remoteTextInput").value.trim();
  if (!text) return showToast("読み上げる言葉を入力してください");
  sendCommand("speak_text", { text }, true);
  $("remoteTextInput").value = "";
  showToast("🗣️ 読み上げを送信しました");
};
$("remoteMediaPrevBtn").onclick = () => sendCommand("media_control", { action: "prev" }, true);
$("remoteMediaPlayBtn").onclick = () => sendCommand("media_control", { action: "play_pause" }, true);
$("remoteMediaNextBtn").onclick = () => sendCommand("media_control", { action: "next" }, true);

const rv = $("remoteVideo");
let vd = null;
function getVidRatio(ev) {
  const r = rv.getBoundingClientRect();
  const vw = rv.videoWidth || r.width, vh = rv.videoHeight || r.height;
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
rv.addEventListener("pointerdown", (e) => { vd = getVidRatio(e); });
rv.addEventListener("pointerup", (e) => {
  if (!vd) return;
  const vu = getVidRatio(e);
  if (Math.hypot(vu.cx - vd.cx, vu.cy - vd.cy) < 14) {
    sendRtcControl({ type: "tap", x: vu.x, y: vu.y }, "remote_tap", { x: vu.x, y: vu.y });
  } else {
    const dur = Math.min(900, Math.max(80, vu.t - vd.t));
    sendRtcControl({ type: "swipe", x1: vd.x, y1: vd.y, x2: vu.x, y2: vu.y, duration: dur }, "remote_swipe", { x1: vd.x, y1: vd.y, x2: vu.x, y2: vu.y, duration: dur });
  }
  vd = null;
});

// ===== ダッシュボード＆その他機能 =====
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
$("openUrlBtn").onclick = () => { const u = $("remoteUrlInput").value.trim(); if (u) { sendCommand("open_url", { url: u }); $("remoteUrlInput").value = ""; } };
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
    div.innerHTML = `<div class="row" style="justify-content:space-between"><div><strong>${escapeHtml(a.name)}</strong> <span class="badge">v${escapeHtml(a.ver)}</span><div class="muted">${escapeHtml(a.pkg)} (${a.sizeMb} MB)</div></div>${apkUrl ? `<a href="${apkUrl}" target="_blank"><button class="sm primary">⬇ APK</button></a>` : ""}</div>`;
    list.appendChild(div);
  });
}
$("appSearchInput").oninput = renderApps;

$("clipSendBtn").onclick = async () => { const t = $("clipInput").value; if (!t.trim()) return; await addDoc(collection(db, "users", currentUser.uid, "clipboard"), { text: t, source: "Web", createdAt: serverTimestamp() }); if (getActiveDevice()) sendCommand("set_clipboard", { text: t }, true); $("clipInput").value = ""; };
$("clipReadBrowserBtn").onclick = async () => { try { $("clipInput").value = await navigator.clipboard.readText(); } catch {} };
$("tlSendBtn").onclick = async () => { const t = $("tlInput").value.trim(); if (!t) return; await addDoc(collection(db, "users", currentUser.uid, "timeline"), { text: t, sender: "Web", createdAt: serverTimestamp() }); $("tlInput").value = ""; };
async function uploadSmallFile(inp) {
  const f = inp.files?.[0]; if (!f) return;
  if (f.size > 520 * 1024) return showToast("500KB超はLANファイルサーバーを使ってください");
  const r = new FileReader(); r.onload = async () => { await addDoc(collection(db, "users", currentUser.uid, "timeline"), { text: "", fileName: f.name, fileType: f.type, fileData: r.result, sender: "Web", createdAt: serverTimestamp() }); inp.value = ""; showToast("送信しました"); };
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

window.addEventListener("beforeunload", () => stopRtcSession(true, false));
refreshWebCallUi();
