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
  const el = $("toast");
  el.textContent = msg;
  el.classList.add("show");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove("show"), 2600);
}
function escapeHtml(s) {
  return String(s ?? "").replace(/[&<>"']/g, (m) => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[m]));
}

// テーマ
const themeSelect = $("themeSelect");
const savedTheme = localStorage.getItem("ld_theme") || "dark";
document.documentElement.setAttribute("data-theme", savedTheme);
themeSelect.value = savedTheme;
themeSelect.onchange = () => {
  document.documentElement.setAttribute("data-theme", themeSelect.value);
  localStorage.setItem("ld_theme", themeSelect.value);
};

// 状態
let currentUser = null;
let devices = [];
let selectedDeviceId = localStorage.getItem("ld_selected_device") || null;
let unsubs = [];
let deviceUnsubs = [];
let allNotifs = [];
let allApps = [];
let mutedPkgs = new Set(JSON.parse(localStorage.getItem("ld_muted_pkgs") || "[]"));
let camLiveTimer = null;
let lastNotifId = null;

function clearAllUnsubs() {
  unsubs.forEach((f) => f && f()); unsubs = [];
  deviceUnsubs.forEach((f) => f && f()); deviceUnsubs = [];
  stopCamLive();
}

// タブ切替
document.querySelectorAll(".tab-btn").forEach((btn) => {
  btn.onclick = () => {
    document.querySelectorAll(".tab-btn").forEach((b) => b.classList.remove("active"));
    document.querySelectorAll(".tab-panel").forEach((p) => p.classList.add("hidden"));
    btn.classList.add("active");
    $("tab-" + btn.dataset.tab).classList.remove("hidden");
    if (btn.dataset.tab !== "camera") stopCamLive();
  };
});

// Auth
$("googleLoginBtn").onclick = async () => {
  $("authError").textContent = "";
  try { await signInWithPopup(auth, googleProvider); }
  catch (e) { $("authError").textContent = "Googleログイン失敗: " + e.message; }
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
const doLogout = async () => { clearAllUnsubs(); await signOut(auth); showToast("ログアウトしました"); };
$("logoutTopBtn").onclick = doLogout;
$("switchAccountBtn").onclick = doLogout;

onAuthStateChanged(auth, (user) => {
  clearAllUnsubs();
  currentUser = user;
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
  $("adminTabBtn").classList.toggle("hidden", user.email !== ADMIN_EMAIL);
  subscribeAll(user.uid);
  checkLatestRelease();
});

function isOnline(d) {
  if (!d || !d.online) return false;
  const ts = d.lastSeen?.toMillis ? d.lastSeen.toMillis() : 0;
  return (Date.now() - ts) < 95000;
}
function getSelectedDevice() {
  return devices.find((d) => d.id === selectedDeviceId) || devices[0] || null;
}

function subscribeDeviceExtras(uid, deviceId) {
  deviceUnsubs.forEach((f) => f && f());
  deviceUnsubs = [];
  if (!deviceId) { allApps = []; renderApps(); return; }
  deviceUnsubs.push(onSnapshot(doc(db, "users", uid, "devices", deviceId, "meta", "apps"), (snap) => {
    allApps = snap.exists() ? (snap.data().items || []) : [];
    renderApps();
  }));
}

function subscribeAll(uid) {
  // 1. 端末
  unsubs.push(onSnapshot(collection(db, "users", uid, "devices"), (snap) => {
    const prevId = selectedDeviceId;
    devices = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
    if (!devices.some((d) => d.id === selectedDeviceId)) {
      selectedDeviceId = devices[0]?.id || null;
    }
    if (selectedDeviceId !== prevId || deviceUnsubs.length === 0) {
      subscribeDeviceExtras(uid, selectedDeviceId);
    }
    renderDevices(); renderDashboard(); renderAdminDevices();
  }));

  // 2. 通知ミラーリング
  const qNotif = query(collection(db, "users", uid, "notifications"), orderBy("createdAt", "desc"), limit(60));
  unsubs.push(onSnapshot(qNotif, (snap) => {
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

  // 3. バッテリーアラート設定
  unsubs.push(onSnapshot(doc(db, "users", uid, "settings", "alerts"), (snap) => {
    if (snap.exists()) {
      $("batLowInput").value = snap.data().batLow ?? 20;
      $("batHighInput").value = snap.data().batHigh ?? 80;
    }
  }));

  // 4. リモートカメラ スナップ履歴
  const qCam = query(collection(db, "users", uid, "camera_snaps"), orderBy("createdAt", "desc"), limit(10));
  unsubs.push(onSnapshot(qCam, (snap) => {
    const list = $("camSnapList");
    list.innerHTML = "";
    snap.forEach((docSnap) => {
      const c = docSnap.data();
      const div = document.createElement("div");
      div.className = "item";
      const time = c.createdAt?.toDate ? c.createdAt.toDate().toLocaleString("ja-JP") : "保存中";
      div.innerHTML = `
        <div class="item-meta"><span>📷 ${escapeHtml(c.facing || "back")} (${escapeHtml(c.deviceName || "")})</span><span>${time}</span></div>
        <img class="cam-preview" src="${c.imageData}" />
        <div class="row mt">
          <a href="${c.imageData}" download="linkerdroid-cam-${Date.now()}.jpg"><button class="sm primary">⬇ 保存</button></a>
          <button class="sm del-cam" style="color:var(--danger)">削除</button>
        </div>`;
      div.querySelector(".del-cam").onclick = () => deleteDoc(doc(db, "users", uid, "camera_snaps", docSnap.id));
      list.appendChild(div);
    });
  }));

  // 5. クリップボード
  const qClip = query(collection(db, "users", uid, "clipboard"), orderBy("createdAt", "desc"), limit(30));
  unsubs.push(onSnapshot(qClip, (snap) => {
    const list = $("clipList");
    list.innerHTML = "";
    snap.forEach((docSnap) => {
      const c = docSnap.data();
      const div = document.createElement("div");
      div.className = "item";
      const time = c.createdAt?.toDate ? c.createdAt.toDate().toLocaleString("ja-JP") : "同期中";
      div.innerHTML = `
        <div class="item-meta"><span>${escapeHtml(c.source || "Web")}</span><span>${time}</span></div>
        <div style="white-space:pre-wrap;margin-bottom:8px">${escapeHtml(c.text)}</div>
        <div class="row">
          <button class="sm copy-c">コピー</button>
          <button class="sm push-c">スマホへ送る</button>
          <button class="sm del-c" style="color:var(--danger)">削除</button>
        </div>`;
      div.querySelector(".copy-c").onclick = () => { navigator.clipboard.writeText(c.text || ""); showToast("コピーしました"); };
      div.querySelector(".push-c").onclick = () => sendCommand("set_clipboard", { text: c.text || "" });
      div.querySelector(".del-c").onclick = () => deleteDoc(doc(db, "users", uid, "clipboard", docSnap.id));
      list.appendChild(div);
    });
  }));

  // 6. タイムライン（画像＋音声再生対応）
  const qTl = query(collection(db, "users", uid, "timeline"), orderBy("createdAt", "desc"), limit(50));
  unsubs.push(onSnapshot(qTl, (snap) => {
    const list = $("tlList");
    list.innerHTML = "";
    snap.forEach((docSnap) => {
      const t = docSnap.data();
      const div = document.createElement("div");
      div.className = "item";
      const time = t.createdAt?.toDate ? t.createdAt.toDate().toLocaleString("ja-JP") : "送信中";
      let body = "";
      if (t.text) {
        const safe = escapeHtml(t.text).replace(/(https?:\/\/[^\s]+)/g, '<a href="$1" target="_blank">$1</a>');
        body += `<div style="white-space:pre-wrap">${safe}</div>`;
      }
      if (t.fileData && t.fileName) {
        const ft = t.fileType || "";
        if (ft.startsWith("image/")) body += `<img class="timeline-img" src="${t.fileData}" />`;
        else if (ft.startsWith("audio/")) body += `<audio controls style="width:100%;margin-top:8px" src="${t.fileData}"></audio>`;
        body += `<div class="mt"><a href="${t.fileData}" download="${escapeHtml(t.fileName)}"><button class="sm primary">⬇ ${escapeHtml(t.fileName)}</button></a></div>`;
      }
      div.innerHTML = `<div class="item-meta"><span>${escapeHtml(t.sender || "Web")}</span><span>${time}</span></div>${body}<div class="row mt"><button class="sm del-t" style="color:var(--danger)">削除</button></div>`;
      div.querySelector(".del-t").onclick = () => deleteDoc(doc(db, "users", uid, "timeline", docSnap.id));
      list.appendChild(div);
    });
  }));

  // 7. お知らせ
  unsubs.push(onSnapshot(doc(db, "system", "config"), (s) => {
    if (!s.exists()) return;
    const d = s.data();
    $("announceBanner").classList.toggle("hidden", !d.notice);
    $("announceText").textContent = d.notice || "";
    $("adminNoticeInput").value = d.notice || "";
    $("adminVersionInput").value = d.latestVersion || "1.1.0";
  }, () => {}));
}

function renderDevices() {
  const strip = $("deviceStrip");
  strip.innerHTML = "";
  devices.forEach((d) => {
    const chip = document.createElement("div");
    chip.className = "device-chip" + (d.id === selectedDeviceId ? " active" : "");
    chip.innerHTML = `
      <div style="font-weight:700"><span class="dot ${isOnline(d) ? "online" : ""}"></span>${escapeHtml(d.name || d.model || "Android")}</div>
      <div class="muted" style="margin-top:4px">🔋 ${d.battery ?? "--"}% ・ v${escapeHtml(d.appVersion || "1.0")}</div>`;
    chip.onclick = () => {
      selectedDeviceId = d.id;
      localStorage.setItem("ld_selected_device", d.id);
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
  $("stModel").textContent = `${d.model || "--"} (v${d.appVersion || "1.0.0"})`;

  if (d.volMediaMax) $("volMediaRange").max = d.volMediaMax;
  if (d.volMedia !== undefined) { $("volMediaRange").value = d.volMedia; $("volMediaVal").textContent = d.volMedia; }
  if (d.volRingMax) $("volRingRange").max = d.volRingMax;
  if (d.volRing !== undefined) { $("volRingRange").value = d.volRing; $("volRingVal").textContent = d.volRing; }

  const lanUrl = d.localIp ? `http://${d.localIp}:${d.serverPort || 8080}/?token=${encodeURIComponent(d.serverToken || "")}` : "";
  $("lanUrlText").textContent = lanUrl || "ローカルIP未取得";
  $("openLanBtn").onclick = () => lanUrl ? window.open(lanUrl, "_blank") : showToast("ローカルIP未取得");
  $("copyLanBtn").onclick = () => { if (lanUrl) { navigator.clipboard.writeText(lanUrl); showToast("コピーしました"); } };
}

function renderNotifs() {
  const kw = $("notifSearchInput").value.trim().toLowerCase();
  const bar = $("mutedAppsBar");
  bar.innerHTML = "";
  mutedPkgs.forEach((pkg) => {
    const b = document.createElement("button");
    b.className = "sm";
    b.textContent = `🔇 ${pkg} ×`;
    b.onclick = () => { mutedPkgs.delete(pkg); localStorage.setItem("ld_muted_pkgs", JSON.stringify([...mutedPkgs])); renderNotifs(); };
    bar.appendChild(b);
  });

  const list = $("notifList");
  list.innerHTML = "";
  allNotifs.filter((n) => {
    if (mutedPkgs.has(n.packageName)) return false;
    if (!kw) return true;
    return `${n.appName} ${n.title} ${n.text}`.toLowerCase().includes(kw);
  }).forEach((n) => {
    const div = document.createElement("div");
    div.className = "item";
    const time = n.createdAt?.toDate ? n.createdAt.toDate().toLocaleString("ja-JP") : "";
    div.innerHTML = `
      <div class="item-meta"><span><strong>${escapeHtml(n.appName || n.packageName)}</strong> (${escapeHtml(n.deviceName || "")})</span><span>${time}</span></div>
      <div style="font-weight:700">${escapeHtml(n.title || "")}</div>
      <div class="muted" style="margin-top:3px;white-space:pre-wrap">${escapeHtml(n.text || "")}</div>
      <div class="row mt"><button class="sm mute-btn">🔇 このアプリをミュート</button></div>`;
    div.querySelector(".mute-btn").onclick = () => {
      if (n.packageName) { mutedPkgs.add(n.packageName); localStorage.setItem("ld_muted_pkgs", JSON.stringify([...mutedPkgs])); renderNotifs(); }
    };
    list.appendChild(div);
  });
}
$("notifSearchInput").oninput = renderNotifs;

function renderApps() {
  const kw = $("appSearchInput").value.trim().toLowerCase();
  const list = $("appList");
  list.innerHTML = "";
  const d = getSelectedDevice();
  const filtered = allApps.filter((a) => !kw || `${a.name} ${a.pkg}`.toLowerCase().includes(kw));
  if (!filtered.length) {
    list.innerHTML = `<div class="muted">アプリ一覧がありません。「🔄 スマホから一覧を取得」を押してください。</div>`;
    return;
  }
  filtered.forEach((a) => {
    const div = document.createElement("div");
    div.className = "item";
    const apkUrl = d?.localIp ? `http://${d.localIp}:${d.serverPort || 8080}/api/apk?pkg=${encodeURIComponent(a.pkg)}&token=${encodeURIComponent(d.serverToken || "")}` : "";
    div.innerHTML = `
      <div class="row" style="justify-content:space-between">
        <div><strong>${escapeHtml(a.name)}</strong> <span class="badge">v${escapeHtml(a.ver || "")}</span><div class="muted">${escapeHtml(a.pkg)} (${a.sizeMb || "?"} MB)</div></div>
        ${apkUrl ? `<a href="${apkUrl}" target="_blank"><button class="sm primary">⬇ APK抽出</button></a>` : ""}
      </div>`;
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

async function sendCommand(type, payload = {}) {
  const d = getSelectedDevice();
  if (!currentUser || !d) return showToast("端末を選択してください");
  await addDoc(collection(db, "users", currentUser.uid, "devices", d.id, "commands"), {
    type, payload, status: "pending", createdAt: serverTimestamp()
  });
  showToast("コマンドを送信しました！");
}

// 各種ボタン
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

// 通知＆バッテリーアラート
$("enableBrowserNotifBtn").onclick = async () => {
  if (!("Notification" in window)) return showToast("このブラウザは非対応です");
  const p = await Notification.requestPermission();
  showToast(p === "granted" ? "ブラウザ通知をONにしました！" : "許可されませんでした");
};
$("clearNotifBtn").onclick = async () => {
  if (!currentUser || !confirm("通知履歴をすべて消しますか？")) return;
  const snap = await getDocs(collection(db, "users", currentUser.uid, "notifications"));
  for (const d of snap.docs) await deleteDoc(d.ref);
  showToast("通知履歴をクリアしました");
};
$("saveBatAlertBtn").onclick = async () => {
  if (!currentUser) return;
  await setDoc(doc(db, "users", currentUser.uid, "settings", "alerts"), {
    batLow: Number($("batLowInput").value) || 20,
    batHigh: Number($("batHighInput").value) || 80,
    updatedAt: serverTimestamp()
  }, { merge: true });
  showToast("バッテリーアラート設定を保存しました！");
};

// リモートカメラ＆音声
$("camSnapBtn").onclick = () => {
  $("camStatusText").textContent = "📸 撮影コマンド送信中... 数秒後に下へ画像が届きます";
  sendCommand("camera_snap", { facing: $("camFacingSelect").value, flash: $("camFlashCheck").checked });
};

function stopCamLive() {
  if (camLiveTimer) { clearInterval(camLiveTimer); camLiveTimer = null; }
  $("camLiveBtn").textContent = "🎥 LANライブ開始";
}
$("camLiveBtn").onclick = () => {
  if (camLiveTimer) { stopCamLive(); return; }
  const d = getSelectedDevice();
  if (!d?.localIp) return showToast("同じWi-Fi内のローカルIPが取得できていません");
  const img = $("camLiveImg");
  img.classList.remove("hidden");
  $("camLiveBtn").textContent = "⏹ ライブ停止";
  const fetchFrame = () => {
    const facing = $("camFacingSelect").value;
    const flash = $("camFlashCheck").checked ? "1" : "0";
    img.src = `http://${d.localIp}:${d.serverPort || 8080}/api/camera/snap?facing=${facing}&flash=${flash}&token=${encodeURIComponent(d.serverToken || "")}&t=${Date.now()}`;
  };
  fetchFrame();
  camLiveTimer = setInterval(fetchFrame, 1500);
};

$("ttsSendBtn").onclick = () => {
  const text = $("ttsInput").value.trim();
  if (!text) return;
  sendCommand("speak_text", { text });
  $("ttsInput").value = "";
};
$("recStartBtn").onclick = () => {
  const seconds = Number($("recSecSelect").value) || 5;
  sendCommand("record_audio", { seconds });
  showToast(`${seconds}秒間録音します。完了後にタイムラインへ届きます！`);
};

// アプリ同期
$("syncAppsBtn").onclick = () => sendCommand("sync_apps");

// クリップボード・タイムライン
$("clipSendBtn").onclick = async () => {
  const text = $("clipInput").value;
  if (!text.trim() || !currentUser) return;
  await addDoc(collection(db, "users", currentUser.uid, "clipboard"), { text, source: "Web", createdAt: serverTimestamp() });
  if (getSelectedDevice()) await sendCommand("set_clipboard", { text });
  $("clipInput").value = "";
};
$("clipReadBrowserBtn").onclick = async () => {
  try { $("clipInput").value = await navigator.clipboard.readText(); showToast("貼付しました"); } catch { showToast("権限が必要です"); }
};
$("tlSendBtn").onclick = async () => {
  const text = $("tlInput").value.trim();
  if (!text || !currentUser) return;
  await addDoc(collection(db, "users", currentUser.uid, "timeline"), { text, sender: "Web", createdAt: serverTimestamp() });
  $("tlInput").value = "";
};
async function uploadSmallFile(inp) {
  const file = inp.files?.[0];
  if (!file || !currentUser) return showToast("ファイルを選択してください");
  if (file.size > 520 * 1024) return showToast("500KB超はLANファイルサーバーを使ってください");
  const r = new FileReader();
  r.onload = async () => {
    await addDoc(collection(db, "users", currentUser.uid, "timeline"), {
      text: "", fileName: file.name, fileType: file.type, fileData: r.result, sender: "Web", createdAt: serverTimestamp()
    });
    inp.value = ""; showToast("送信しました");
  };
  r.readAsDataURL(file);
}
$("tlFileBtn").onclick = () => uploadSmallFile($("tlFileInput"));
$("quickFileSendBtn").onclick = () => uploadSmallFile($("quickFileInput"));

// リリース・リセット・管理者
async function checkLatestRelease() {
  try {
    const res = await fetch(REPO_API);
    const data = await res.json();
    const apk = (data.assets || []).find((a) => a.name.endsWith(".apk"));
    $("releaseInfo").textContent = `最新リリース: ${data.tag_name}`;
    if (apk) $("downloadApkBtn").href = apk.browser_download_url;
  } catch { $("releaseInfo").textContent = "リリース情報取得待ち"; }
}
$("checkReleaseBtn").onclick = checkLatestRelease;

$("resetDataBtn").onclick = async () => {
  if ($("resetConfirmInput").value.trim() !== "RESET") return showToast("RESET と入力してください");
  if (!confirm("全データを削除しますか？")) return;
  for (const col of ["clipboard", "timeline", "notifications", "camera_snaps", "devices"]) {
    const snap = await getDocs(collection(db, "users", currentUser.uid, col));
    for (const d of snap.docs) await deleteDoc(d.ref);
  }
  $("resetConfirmInput").value = ""; showToast("リセットしました");
};

$("adminSaveBtn").onclick = async () => {
  try {
    await setDoc(doc(db, "system", "config"), {
      notice: $("adminNoticeInput").value.trim(),
      latestVersion: $("adminVersionInput").value.trim() || "1.1.0",
      updatedAt: serverTimestamp()
    }, { merge: true });
    showToast("保存しました！");
  } catch (e) { showToast("権限エラー: " + e.message); }
};
