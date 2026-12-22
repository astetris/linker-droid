import { initializeApp } from "https://www.gstatic.com/firebasejs/10.12.2/firebase-app.js";
import {
  getAuth, onAuthStateChanged, signInWithEmailAndPassword,
  createUserWithEmailAndPassword, signInWithPopup, GoogleAuthProvider, signOut
} from "https://www.gstatic.com/firebasejs/10.12.2/firebase-auth.js";
import {
  getFirestore, collection, doc, setDoc, addDoc, deleteDoc, getDocs,
  onSnapshot, query, orderBy, limit, serverTimestamp
} from "https://www.gstatic.com/firebasejs/10.12.2/firebase-firestore.js";

const firebaseConfig = {
  apiKey: "AIzaSyDMj3ERNp3nAHF0YzbXs_vc41shgTv8ZJg",
  authDomain: "linker-droid.firebaseapp.com",
  projectId: "linker-droid",
  storageBucket: "linker-droid.firebasestorage.app",
  messagingSenderId: "447858658087"
};

const ADMIN_EMAIL = "asterism1246@gmail.com";
const REPO_API = "https://api.github.com/repos/astetris/linker-droid/releases/latest";

const app = initializeApp(firebaseConfig);
const auth = getAuth(app);
const db = getFirestore(app);
const googleProvider = new GoogleAuthProvider();

if ("serviceWorker" in navigator) navigator.serviceWorker.register("./sw.js").catch(() => {});

const $ = (id) => document.getElementById(id);
let toastTimer;
function showToast(msg) {
  const el = $("toast"); el.textContent = msg; el.classList.add("show");
  clearTimeout(toastTimer); toastTimer = setTimeout(() => el.classList.remove("show"), 2600);
}
function escapeHtml(s) {
  return String(s ?? "").replace(/[&<>"']/g, (m) => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[m]));
}

const themeSelect = $("themeSelect");
const savedTheme = localStorage.getItem("ld_theme") || "dark";
document.documentElement.setAttribute("data-theme", savedTheme);
themeSelect.value = savedTheme;
themeSelect.onchange = () => {
  document.documentElement.setAttribute("data-theme", themeSelect.value);
  localStorage.setItem("ld_theme", themeSelect.value);
};

let currentUser = null, devices = [];
let selectedDeviceId = localStorage.getItem("ld_selected_device") || null;
let unsubs = [], deviceUnsubs = [], allNotifs = [], allApps = [];
let mutedPkgs = new Set(JSON.parse(localStorage.getItem("ld_muted_pkgs") || "[]"));
let camLiveTimer = null, screenLanTimer = null, cloudScreenUnsub = null, lastNotifId = null;

function clearAllUnsubs() {
  unsubs.forEach((f) => f && f()); unsubs = [];
  deviceUnsubs.forEach((f) => f && f()); deviceUnsubs = [];
  stopCamLive(); stopScreenMirror();
}

document.querySelectorAll(".tab-btn").forEach((btn) => {
  btn.onclick = () => {
    document.querySelectorAll(".tab-btn").forEach((b) => b.classList.remove("active"));
    document.querySelectorAll(".tab-panel").forEach((p) => p.classList.add("hidden"));
    btn.classList.add("active");
    $("tab-" + btn.dataset.tab).classList.remove("hidden");
    if (btn.dataset.tab !== "camera") stopCamLive();
    if (btn.dataset.tab !== "remote") stopScreenMirror();
  };
});

$("googleLoginBtn").onclick = async () => {
  $("authError").textContent = "";
  try { await signInWithPopup(auth, googleProvider); } catch (e) { $("authError").textContent = "Googleログイン失敗: " + e.message; }
};
$("loginBtn").onclick = async () => {
  $("authError").textContent = "";
  try { await signInWithEmailAndPassword(auth, $("emailInput").value.trim(), $("passInput").value); } catch (e) { $("authError").textContent = "ログイン失敗: " + e.message; }
};
$("signupBtn").onclick = async () => {
  $("authError").textContent = "";
  try { await createUserWithEmailAndPassword(auth, $("emailInput").value.trim(), $("passInput").value); } catch (e) { $("authError").textContent = "登録失敗: " + e.message; }
};
const doLogout = async () => { clearAllUnsubs(); await signOut(auth); showToast("ログアウトしました"); };
$("logoutTopBtn").onclick = doLogout;
$("switchAccountBtn").onclick = doLogout;

onAuthStateChanged(auth, (user) => {
  clearAllUnsubs(); currentUser = user;
  if (!user) { $("authView").classList.remove("hidden"); $("appView").classList.add("hidden"); return; }
  $("authView").classList.add("hidden"); $("appView").classList.remove("hidden");
  $("userEmailLabel").textContent = user.email || user.uid;
  $("settingsEmail").textContent = user.email || "(なし)";
  $("settingsUid").textContent = user.uid;
  $("adminTabBtn").classList.toggle("hidden", user.email !== ADMIN_EMAIL);
  subscribeAll(user.uid); checkLatestRelease();
});

function isOnline(d) {
  if (!d || !d.online) return false;
  const ts = d.lastSeen?.toMillis ? d.lastSeen.toMillis() : 0;
  return (Date.now() - ts) < 95000;
}
function getSelectedDevice() { return devices.find((d) => d.id === selectedDeviceId) || devices[0] || null; }

function subscribeDeviceExtras(uid, deviceId) {
  deviceUnsubs.forEach((f) => f && f()); deviceUnsubs = [];
  if (!deviceId) { allApps = []; renderApps(); return; }
  deviceUnsubs.push(onSnapshot(doc(db, "users", uid, "devices", deviceId, "meta", "apps"), (snap) => {
    allApps = snap.exists() ? (snap.data().items || []) : []; renderApps();
  }));
}

function subscribeAll(uid) {
  unsubs.push(onSnapshot(collection(db, "users", uid, "devices"), (snap) => {
    const prevId = selectedDeviceId;
    devices = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
    if (!devices.some((d) => d.id === selectedDeviceId)) selectedDeviceId = devices[0]?.id || null;
    if (selectedDeviceId !== prevId || deviceUnsubs.length === 0) subscribeDeviceExtras(uid, selectedDeviceId);
    renderDevices(); renderDashboard(); renderAdminDevices();
  }));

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
  }));

  unsubs.push(onSnapshot(doc(db, "users", uid, "settings", "alerts"), (snap) => {
    if (snap.exists()) { $("batLowInput").value = snap.data().batLow ?? 20; $("batHighInput").value = snap.data().batHigh ?? 80; }
  }));

  unsubs.push(onSnapshot(query(collection(db, "users", uid, "camera_snaps"), orderBy("createdAt", "desc"), limit(10)), (snap) => {
    const list = $("camSnapList"); list.innerHTML = "";
    snap.forEach((docSnap) => {
      const c = docSnap.data(), div = document.createElement("div"); div.className = "item";
      const time = c.createdAt?.toDate ? c.createdAt.toDate().toLocaleString("ja-JP") : "保存中";
      div.innerHTML = `<div class="item-meta"><span>📷 ${escapeHtml(c.facing)} (${escapeHtml(c.deviceName)})</span><span>${time}</span></div><img class="cam-preview" src="${c.imageData}" /><div class="row mt"><a href="${c.imageData}" download="cam-${Date.now()}.jpg"><button class="sm primary">⬇ 保存</button></a><button class="sm del-cam" style="color:var(--danger)">削除</button></div>`;
      div.querySelector(".del-cam").onclick = () => deleteDoc(doc(db, "users", uid, "camera_snaps", docSnap.id));
      list.appendChild(div);
    });
  }));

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
  }));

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
  }));

  unsubs.push(onSnapshot(doc(db, "system", "config"), (s) => {
    if (!s.exists()) return;
    const d = s.data();
    $("announceBanner").classList.toggle("hidden", !d.notice);
    $("announceText").textContent = d.notice || "";
    $("adminNoticeInput").value = d.notice || "";
    $("adminVersionInput").value = d.latestVersion || "1.2.0";
  }, () => {}));
}

function renderDevices() {
  const strip = $("deviceStrip"); strip.innerHTML = "";
  devices.forEach((d) => {
    const chip = document.createElement("div");
    chip.className = "device-chip" + (d.id === selectedDeviceId ? " active" : "");
    chip.innerHTML = `<div style="font-weight:700"><span class="dot ${isOnline(d) ? "online" : ""}"></span>${escapeHtml(d.name || d.model)}</div><div class="muted" style="margin-top:4px">🔋 ${d.battery ?? "--"}% ・ ${d.screenSharing ? "🖥️共有中" : "待機"} ・ v${escapeHtml(d.appVersion || "1.0")}</div>`;
    chip.onclick = () => {
      selectedDeviceId = d.id; localStorage.setItem("ld_selected_device", d.id);
      if (currentUser) subscribeDeviceExtras(currentUser.uid, d.id);
      renderDevices(); renderDashboard();
    };
    strip.appendChild(chip);
  });
}

function renderDashboard() {
  const d = getSelectedDevice();
  $("noDeviceNotice").classList.toggle("hidden", !!d);
  $("dashboardContent").classList.toggle("hidden", !d);
  if (!d) { $("lanUrlText").textContent = "端末未接続"; return; }
  const bat = d.battery ?? 0;
  $("stBattery").textContent = `${bat}% ${d.isCharging ? "⚡充電中" : ""}`;
  $("barBattery").style.width = `${bat}%`;
  $("stTemp").textContent = `${d.batteryTemp ?? "--"}°C / ${isOnline(d) ? "🟢 オンライン" : "⚪ オフライン"}`;
  const stTotal = d.storageTotalMb || 1, stFree = d.storageFreeMb || 0;
  $("stStorage").textContent = `空き ${(stFree/1024).toFixed(1)} GB / ${(stTotal/1024).toFixed(1)} GB`;
  $("barStorage").style.width = `${Math.min(100, Math.round(((stTotal-stFree)/stTotal)*100))}%`;
  const ramTotal = d.ramTotalMb || 1, ramUsed = d.ramUsedMb || 0;
  $("stRam").textContent = `${(ramUsed/1024).toFixed(1)} GB / ${(ramTotal/1024).toFixed(1)} GB`;
  $("barRam").style.width = `${Math.min(100, Math.round((ramUsed/ramTotal)*100))}%`;
  $("stNet").textContent = `${d.wifiSsid || "Wi-Fi"} (${d.localIp || "--"}:${d.serverPort || 8080})`;
  $("stRemoteCaps").textContent = `共有:${d.screenSharing ? "🟢ON" : "⚪OFF"} / 遠隔タッチ:${d.accessibilityEnabled ? "🟢ON" : "⚪OFF"}`;

  if (d.volMediaMax) $("volMediaRange").max = d.volMediaMax;
  if (d.volMedia !== undefined) { $("volMediaRange").value = d.volMedia; $("volMediaVal").textContent = d.volMedia; }
  if (d.volRingMax) $("volRingRange").max = d.volRingMax;
  if (d.volRing !== undefined) { $("volRingRange").value = d.volRing; $("volRingVal").textContent = d.volRing; }

  const lanUrl = d.localIp ? `http://${d.localIp}:${d.serverPort || 8080}/?token=${encodeURIComponent(d.serverToken || "")}` : "";
  $("lanUrlText").textContent = lanUrl || "ローカルIP未取得";
  $("openLanBtn").onclick = () => lanUrl ? window.open(lanUrl, "_blank") : showToast("IP未取得");
  $("copyLanBtn").onclick = () => { if (lanUrl) { navigator.clipboard.writeText(lanUrl); showToast("コピーしました"); } };
}

// ===== 画面ミラーリング＆遠隔タッチ =====
function stopScreenMirror() {
  if (screenLanTimer) { clearInterval(screenLanTimer); screenLanTimer = null; }
  if (cloudScreenUnsub) { cloudScreenUnsub(); cloudScreenUnsub = null; }
  if (currentUser && getSelectedDevice() && $("screenModeSelect").value === "cloud") {
    sendCommand("cloud_screen_stop", {}, true);
  }
}

$("screenStartBtn").onclick = () => {
  stopScreenMirror();
  const d = getSelectedDevice();
  if (!d) return showToast("端末を選択してください");
  const mode = $("screenModeSelect").value;
  const img = $("remoteScreenImg");
  img.classList.remove("hidden");
  $("screenPlaceholder").classList.add("hidden");

  if (mode === "lan") {
    if (!d.localIp) return showToast("ローカルIPが未取得です。外出先ならクラウド経由を選んでください");
    $("screenStatusMsg").textContent = "🚀 LAN高速ミラーリング中...（画面クリックでタップ、ドラッグでスワイプ）";
    const loadFrame = () => {
      img.src = `http://${d.localIp}:${d.serverPort || 8080}/api/screen?token=${encodeURIComponent(d.serverToken || "")}&t=${Date.now()}`;
    };
    loadFrame();
    screenLanTimer = setInterval(loadFrame, 350);
  } else {
    $("screenStatusMsg").textContent = "☁️ クラウド経由ミラーリング開始中（約1.5秒更新・3分で自動停止）...";
    sendCommand("cloud_screen_start");
    cloudScreenUnsub = onSnapshot(doc(db, "users", currentUser.uid, "devices", d.id, "meta", "screen"), (snap) => {
      if (snap.exists() && snap.data().imageData) {
        img.src = snap.data().imageData;
        $("screenStatusMsg").textContent = "☁️ クラウド経由ミラーリング受信中（クリックでタップ／ドラッグでスワイプ）";
      }
    });
  }
};
$("screenStopBtn").onclick = () => {
  stopScreenMirror();
  $("screenStatusMsg").textContent = "⏹ 画面共有を停止しました";
};

async function sendRemoteInput(params, cmdType, cmdPayload) {
  const d = getSelectedDevice();
  if (!d) return;
  if ($("screenModeSelect").value === "lan" && d.localIp) {
    try {
      const q = new URLSearchParams({ ...params, token: d.serverToken || "" }).toString();
      await fetch(`http://${d.localIp}:${d.serverPort || 8080}/api/input?${q}`, { method: "POST", mode: "no-cors" });
      return;
    } catch {}
  }
  await sendCommand(cmdType, cmdPayload, true);
}

let pointerDownPos = null;
const screenImg = $("remoteScreenImg");
screenImg.addEventListener("pointerdown", (e) => {
  const rect = screenImg.getBoundingClientRect();
  pointerDownPos = {
    x: Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width)),
    y: Math.max(0, Math.min(1, (e.clientY - rect.top) / rect.height)),
    px: e.clientX, py: e.clientY
  };
});
screenImg.addEventListener("pointerup", (e) => {
  if (!pointerDownPos) return;
  const rect = screenImg.getBoundingClientRect();
  const upX = Math.max(0, Math.min(1, (e.clientX - rect.left) / rect.width));
  const upY = Math.max(0, Math.min(1, (e.clientY - rect.top) / rect.height));
  const dist = Math.hypot(e.clientX - pointerDownPos.px, e.clientY - pointerDownPos.py);
  if (dist < 14) {
    sendRemoteInput({ type: "tap", x: upX.toFixed(4), y: upY.toFixed(4) }, "remote_tap", { x: upX, y: upY });
  } else {
    sendRemoteInput(
      { type: "swipe", x1: pointerDownPos.x.toFixed(4), y1: pointerDownPos.y.toFixed(4), x2: upX.toFixed(4), y2: upY.toFixed(4) },
      "remote_swipe",
      { x1: pointerDownPos.x, y1: pointerDownPos.y, x2: upX, y2: upY }
    );
  }
  pointerDownPos = null;
});

document.querySelectorAll(".nav-btn").forEach((b) => {
  b.onclick = () => {
    const action = b.dataset.key;
    sendRemoteInput({ type: "key", action }, "remote_key", { action });
    showToast(`操作送信: ${b.textContent}`);
  };
});
$("remoteTextBtn").onclick = () => {
  const text = $("remoteTextInput").value;
  if (!text) return;
  sendRemoteInput({ type: "text", text }, "remote_text", { text });
  $("remoteTextInput").value = "";
  showToast("文字を送信しました");
};

// ===== 通知・アプリ・その他 =====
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

function renderApps() {
  const kw = $("appSearchInput").value.trim().toLowerCase();
  const list = $("appList"); list.innerHTML = "";
  const d = getSelectedDevice();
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

function renderAdminDevices() {
  const box = $("adminDeviceList"); box.innerHTML = "";
  devices.forEach((d) => {
    const div = document.createElement("div"); div.className = "item";
    div.innerHTML = `<strong>${escapeHtml(d.model || d.id)}</strong><div class="muted">IP: ${escapeHtml(d.localIp || "--")} / 電池: ${d.battery ?? "--"}% / v${escapeHtml(d.appVersion || "1.0")}</div>`;
    box.appendChild(div);
  });
}

async function sendCommand(type, payload = {}, silent = false) {
  const d = getSelectedDevice();
  if (!currentUser || !d) return !silent && showToast("端末を選択してください");
  await addDoc(collection(db, "users", currentUser.uid, "devices", d.id, "commands"), {
    type, payload, status: "pending", createdAt: serverTimestamp()
  });
  if (!silent) showToast("送信しました！");
}

$("refreshBtn").onclick = () => sendCommand("refresh_status");
$("findStartBtn").onclick = () => sendCommand("find_device_start");
$("findStopBtn").onclick = () => sendCommand("find_device_stop");
$("sendToastBtn").onclick = () => { sendCommand("toast_vibrate", { text: $("toastMsgInput").value.trim() || "LinkerDroid!" }); $("toastMsgInput").value = ""; };
$("openUrlBtn").onclick = () => { const u = $("remoteUrlInput").value.trim(); if (u) { sendCommand("open_url", { url: u }); $("remoteUrlInput").value = ""; } };
$("mediaPrevBtn").onclick = () => sendCommand("media_control", { action: "prev" });
$("mediaPlayBtn").onclick = () => sendCommand("media_control", { action: "play_pause" });
$("mediaNextBtn").onclick = () => sendCommand("media_control", { action: "next" });
$("volMediaRange").onchange = (e) => { $("volMediaVal").textContent = e.target.value; sendCommand("set_volume", { stream: "media", level: Number(e.target.value) }); };
$("volRingRange").onchange = (e) => { $("volRingVal").textContent = e.target.value; sendCommand("set_volume", { stream: "ring", level: Number(e.target.value) }); };
$("enableBrowserNotifBtn").onclick = async () => { const p = await Notification.requestPermission(); showToast(p === "granted" ? "ONにしました" : "拒否されました"); };
$("clearNotifBtn").onclick = async () => { if (!confirm("通知履歴を削除しますか？")) return; const s = await getDocs(collection(db, "users", currentUser.uid, "notifications")); for (const d of s.docs) await deleteDoc(d.ref); };
$("saveBatAlertBtn").onclick = async () => { await setDoc(doc(db, "users", currentUser.uid, "settings", "alerts"), { batLow: Number($("batLowInput").value) || 20, batHigh: Number($("batHighInput").value) || 80 }, { merge: true }); showToast("保存しました"); };
$("camSnapBtn").onclick = () => sendCommand("camera_snap", { facing: $("camFacingSelect").value, flash: $("camFlashCheck").checked });

function stopCamLive() { if (camLiveTimer) { clearInterval(camLiveTimer); camLiveTimer = null; } $("camLiveBtn").textContent = "🎥 LANライブ"; }
$("camLiveBtn").onclick = () => {
  if (camLiveTimer) { stopCamLive(); return; }
  const d = getSelectedDevice(); if (!d?.localIp) return showToast("ローカルIP未取得");
  const img = $("camLiveImg"); img.classList.remove("hidden"); $("camLiveBtn").textContent = "⏹ 停止";
  const fn = () => { img.src = `http://${d.localIp}:${d.serverPort || 8080}/api/camera/snap?facing=${$("camFacingSelect").value}&flash=${$("camFlashCheck").checked ? "1" : "0"}&token=${encodeURIComponent(d.serverToken || "")}&t=${Date.now()}`; };
  fn(); camLiveTimer = setInterval(fn, 1500);
};
$("ttsSendBtn").onclick = () => { const t = $("ttsInput").value.trim(); if (t) { sendCommand("speak_text", { text: t }); $("ttsInput").value = ""; } };
$("recStartBtn").onclick = () => sendCommand("record_audio", { seconds: Number($("recSecSelect").value) || 5 });
$("syncAppsBtn").onclick = () => sendCommand("sync_apps");
$("clipSendBtn").onclick = async () => { const t = $("clipInput").value; if (!t.trim()) return; await addDoc(collection(db, "users", currentUser.uid, "clipboard"), { text: t, source: "Web", createdAt: serverTimestamp() }); if (getSelectedDevice()) sendCommand("set_clipboard", { text: t }, true); $("clipInput").value = ""; };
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
$("adminSaveBtn").onclick = async () => {
  try { await setDoc(doc(db, "system", "config"), { notice: $("adminNoticeInput").value.trim(), latestVersion: $("adminVersionInput").value.trim() || "1.2.0", updatedAt: serverTimestamp() }, { merge: true }); showToast("保存しました"); }
  catch (e) { showToast("権限エラー: " + e.message); }
};


// ===== v1.2 画面共有・遠隔タッチ =====
let scrLanTimer = null;
let scrCloudUnsub = null;
let scrKeepTimer = null;
let scrMode = "lan";

function stopScreenViewer() {
  if (scrLanTimer) { clearInterval(scrLanTimer); scrLanTimer = null; }
  if (scrKeepTimer) { clearInterval(scrKeepTimer); scrKeepTimer = null; }
  if (scrCloudUnsub) { scrCloudUnsub(); scrCloudUnsub = null; }
  $("scrStatus").textContent = "停止中";
}

function sendScreenControl(lanObj, fsType, fsPayload) {
  const d = getSelectedDevice();
  if (!d) return;
  if (scrMode === "lan" && d.localIp) {
    fetch(`http://${d.localIp}:${d.serverPort || 8080}/api/control?token=${encodeURIComponent(d.serverToken || "")}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(lanObj)
    }).catch(() => sendCommand(fsType, fsPayload));
  } else {
    sendCommand(fsType, fsPayload);
  }
}

$("scrStartLanBtn").onclick = () => {
  stopScreenViewer();
  const d = getSelectedDevice();
  if (!d?.localIp) return showToast("ローカルIPがありません。クラウド視聴を使ってください");
  scrMode = "lan";
  $("scrStatus").textContent = `🚀 LAN高速配信中 (${d.localIp}) - クリックでタップ、ドラッグでスワイプ`;
  const img = $("remoteScreenImg");
  const loadFrame = () => {
    img.src = `http://${d.localIp}:${d.serverPort || 8080}/api/screen/frame?token=${encodeURIComponent(d.serverToken || "")}&t=${Date.now()}`;
  };
  loadFrame();
  scrLanTimer = setInterval(loadFrame, 320);
};

$("scrStartCloudBtn").onclick = () => {
  stopScreenViewer();
  const d = getSelectedDevice();
  if (!d || !currentUser) return showToast("端末を選択してください");
  scrMode = "cloud";
  $("scrStatus").textContent = "☁️ クラウド中継視聴中 - クリックでタップ、ドラッグでスワイプ";
  sendCommand("screen_keepalive");
  scrKeepTimer = setInterval(() => sendCommand("screen_keepalive"), 18000);
  scrCloudUnsub = onSnapshot(doc(db, "users", currentUser.uid, "devices", d.id, "meta", "screen"), (snap) => {
    if (snap.exists() && snap.data().imageData) {
      $("remoteScreenImg").src = snap.data().imageData;
    }
  });
};

$("scrStopBtn").onclick = stopScreenViewer;

let pDown = null;
const rImg = $("remoteScreenImg");
function imgRatio(ev) {
  const rect = rImg.getBoundingClientRect();
  return {
    x: Math.max(0, Math.min(1, (ev.clientX - rect.left) / rect.width)),
    y: Math.max(0, Math.min(1, (ev.clientY - rect.top) / rect.height)),
    cx: ev.clientX, cy: ev.clientY, t: Date.now()
  };
}
rImg.addEventListener("pointerdown", (e) => { pDown = imgRatio(e); });
rImg.addEventListener("pointerup", (e) => {
  if (!pDown) return;
  const pUp = imgRatio(e);
  const dist = Math.hypot(pUp.cx - pDown.cx, pUp.cy - pDown.cy);
  if (dist < 14) {
    sendScreenControl({ type: "tap", x: pUp.x, y: pUp.y }, "remote_tap", { x: pUp.x, y: pUp.y });
  } else {
    const dur = Math.min(900, Math.max(100, pUp.t - pDown.t));
    sendScreenControl(
      { type: "swipe", x1: pDown.x, y1: pDown.y, x2: pUp.x, y2: pUp.y, duration: dur },
      "remote_swipe",
      { x1: pDown.x, y1: pDown.y, x2: pUp.x, y2: pUp.y, duration: dur }
    );
  }
  pDown = null;
});

$("webNavBack").onclick = () => sendScreenControl({ type: "nav", action: "back" }, "remote_nav", { action: "back" });
$("webNavHome").onclick = () => sendScreenControl({ type: "nav", action: "home" }, "remote_nav", { action: "home" });
$("webNavRecents").onclick = () => sendScreenControl({ type: "nav", action: "recents" }, "remote_nav", { action: "recents" });
$("webNavNotif").onclick = () => sendScreenControl({ type: "nav", action: "notifications" }, "remote_nav", { action: "notifications" });
$("webRemoteTextBtn").onclick = () => {
  const text = $("webRemoteTextInput").value;
  if (!text) return;
  sendScreenControl({ type: "text", text }, "remote_text", { text });
  $("webRemoteTextInput").value = "";
};
