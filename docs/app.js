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
  messagingSenderId: "447858658087",
};

const ADMIN_EMAIL = "asterism1246@gmail.com";
const REPO_API = "https://api.github.com/repos/astetris/linker-droid/releases/latest";

const app = initializeApp(firebaseConfig);
const auth = getAuth(app);
const db = getFirestore(app);
const googleProvider = new GoogleAuthProvider();

// Service Worker 登録
if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("./sw.js").catch(() => {});
}

// テーマ管理
const themeSelect = document.getElementById("themeSelect");
const savedTheme = localStorage.getItem("ld_theme") || "dark";
document.documentElement.setAttribute("data-theme", savedTheme);
themeSelect.value = savedTheme;
themeSelect.addEventListener("change", () => {
  document.documentElement.setAttribute("data-theme", themeSelect.value);
  localStorage.setItem("ld_theme", themeSelect.value);
});

// UI Helpers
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
  return String(s ?? "").replace(/[&<>"']/g, (m) => ({
    "&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"
  }[m]));
}

// 状態
let currentUser = null;
let devices = [];
let selectedDeviceId = localStorage.getItem("ld_selected_device") || null;
let unsubs = [];

function clearListeners() {
  unsubs.forEach((fn) => fn && fn());
  unsubs = [];
}

// タブ切替
document.querySelectorAll(".tab-btn").forEach((btn) => {
  btn.addEventListener("click", () => {
    document.querySelectorAll(".tab-btn").forEach((b) => b.classList.remove("active"));
    document.querySelectorAll(".tab-panel").forEach((p) => p.classList.add("hidden"));
    btn.classList.add("active");
    $("tab-" + btn.dataset.tab).classList.remove("hidden");
  });
});

// Auth操作
$("loginBtn").onclick = async () => {
  $("authError").textContent = "";
  try {
    await signInWithEmailAndPassword(auth, $("emailInput").value.trim(), $("passInput").value);
  } catch (e) { $("authError").textContent = "ログイン失敗: " + e.message; }
};

$("signupBtn").onclick = async () => {
  $("authError").textContent = "";
  try {
    await createUserWithEmailAndPassword(auth, $("emailInput").value.trim(), $("passInput").value);
    showToast("アカウントを作成しました！");
  } catch (e) { $("authError").textContent = "登録失敗: " + e.message; }
};

$("googleLoginBtn").onclick = async () => {
  $("authError").textContent = "";
  try {
    await signInWithPopup(auth, googleProvider);
  } catch (e) { $("authError").textContent = "Googleログイン失敗: " + e.message; }
};

const doLogout = async () => {
  clearListeners();
  await signOut(auth);
  showToast("ログアウトしました");
};
$("logoutTopBtn").onclick = doLogout;
$("switchAccountBtn").onclick = doLogout;

// Auth状態監視
onAuthStateChanged(auth, (user) => {
  clearListeners();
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

  if (user.email === ADMIN_EMAIL) {
    $("adminTabBtn").classList.remove("hidden");
  } else {
    $("adminTabBtn").classList.add("hidden");
  }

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

function subscribeAll(uid) {
  // 1. 端末一覧
  unsubs.push(onSnapshot(collection(db, "users", uid, "devices"), (snap) => {
    devices = snap.docs.map((docSnap) => ({ id: docSnap.id, ...docSnap.data() }));
    if (!devices.some((d) => d.id === selectedDeviceId)) {
      selectedDeviceId = devices[0]?.id || null;
    }
    renderDevices();
    renderDashboard();
    renderAdminDevices();
  }));

  // 2. クリップボード履歴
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
      div.querySelector(".copy-c").onclick = () => {
        navigator.clipboard.writeText(c.text || "");
        showToast("コピーしました");
      };
      div.querySelector(".push-c").onclick = () => sendCommand("set_clipboard", { text: c.text || "" });
      div.querySelector(".del-c").onclick = () => deleteDoc(doc(db, "users", uid, "clipboard", docSnap.id));
      list.appendChild(div);
    });
  }));

  // 3. タイムライン
  const qTl = query(collection(db, "users", uid, "timeline"), orderBy("createdAt", "desc"), limit(50));
  unsubs.push(onSnapshot(qTl, (snap) => {
    const list = $("tlList");
    list.innerHTML = "";
    snap.forEach((docSnap) => {
      const t = docSnap.data();
      const div = document.createElement("div");
      div.className = "item";
      const time = t.createdAt?.toDate ? t.createdAt.toDate().toLocaleString("ja-JP") : "送信中";
      let bodyHtml = "";
      if (t.text) {
        const safe = escapeHtml(t.text).replace(/(https?:\/\/[^\s]+)/g, '<a href="$1" target="_blank">$1</a>');
        bodyHtml += `<div style="white-space:pre-wrap">${safe}</div>`;
      }
      if (t.fileData && t.fileName) {
        if ((t.fileType || "").startsWith("image/")) {
          bodyHtml += `<img class="timeline-img" src="${t.fileData}" alt="${escapeHtml(t.fileName)}" />`;
        }
        bodyHtml += `<div class="mt"><a href="${t.fileData}" download="${escapeHtml(t.fileName)}"><button class="sm primary">⬇ ${escapeHtml(t.fileName)}</button></a></div>`;
      }
      div.innerHTML = `
        <div class="item-meta"><span>${escapeHtml(t.sender || "Web")}</span><span>${time}</span></div>
        ${bodyHtml}
        <div class="row mt"><button class="sm del-t" style="color:var(--danger)">削除</button></div>`;
      div.querySelector(".del-t").onclick = () => deleteDoc(doc(db, "users", uid, "timeline", docSnap.id));
      list.appendChild(div);
    });
  }));

  // 4. システムお知らせ
  unsubs.push(onSnapshot(doc(db, "system", "config"), (docSnap) => {
    if (!docSnap.exists()) return;
    const data = docSnap.data();
    if (data.notice) {
      $("announceBanner").classList.remove("hidden");
      $("announceText").textContent = data.notice;
    } else {
      $("announceBanner").classList.add("hidden");
    }
    $("adminNoticeInput").value = data.notice || "";
    $("adminVersionInput").value = data.latestVersion || "1.0.0";
  }, () => {}));
}

function renderDevices() {
  const strip = $("deviceStrip");
  strip.innerHTML = "";
  devices.forEach((d) => {
    const chip = document.createElement("div");
    chip.className = "device-chip" + (d.id === selectedDeviceId ? " active" : "");
    const on = isOnline(d);
    chip.innerHTML = `
      <div style="font-weight:700"><span class="dot ${on ? "online" : ""}"></span>${escapeHtml(d.name || d.model || "Android")}</div>
      <div class="muted" style="margin-top:4px">🔋 ${d.battery ?? "--"}% ・ ${escapeHtml(d.localIp || "IP未取得")}</div>`;
    chip.onclick = () => {
      selectedDeviceId = d.id;
      localStorage.setItem("ld_selected_device", d.id);
      renderDevices();
      renderDashboard();
    };
    strip.appendChild(chip);
  });
}

function renderDashboard() {
  const d = getSelectedDevice();
  if (!d) {
    $("noDeviceNotice").classList.remove("hidden");
    $("dashboardContent").classList.add("hidden");
    $("lanUrlText").textContent = "端末未接続";
    return;
  }
  $("noDeviceNotice").classList.add("hidden");
  $("dashboardContent").classList.remove("hidden");

  const bat = d.battery ?? 0;
  $("stBattery").textContent = `${bat}% ${d.isCharging ? "⚡充電中" : ""}`;
  $("barBattery").style.width = `${bat}%`;
  $("stTemp").textContent = `${d.batteryTemp ?? "--"}°C / ${isOnline(d) ? "🟢 オンライン" : "⚪ オフライン"}`;

  const stTotal = d.storageTotalMb || 1;
  const stFree = d.storageFreeMb || 0;
  const stUsedPct = Math.min(100, Math.round(((stTotal - stFree) / stTotal) * 100));
  $("stStorage").textContent = `空き ${(stFree / 1024).toFixed(1)} GB / ${(stTotal / 1024).toFixed(1)} GB`;
  $("barStorage").style.width = `${stUsedPct}%`;

  const ramTotal = d.ramTotalMb || 1;
  const ramUsed = d.ramUsedMb || 0;
  const ramPct = Math.min(100, Math.round((ramUsed / ramTotal) * 100));
  $("stRam").textContent = `${(ramUsed / 1024).toFixed(1)} GB / ${(ramTotal / 1024).toFixed(1)} GB`;
  $("barRam").style.width = `${ramPct}%`;

  $("stNet").textContent = `${d.wifiSsid || "Wi-Fi"} (${d.localIp || "--"}:${d.serverPort || 8080})`;
  $("stModel").textContent = `${d.model || "--"} (Android ${d.androidVersion || "--"})`;

  if (d.volMediaMax) $("volMediaRange").max = d.volMediaMax;
  if (d.volMedia !== undefined) { $("volMediaRange").value = d.volMedia; $("volMediaVal").textContent = d.volMedia; }
  if (d.volRingMax) $("volRingRange").max = d.volRingMax;
  if (d.volRing !== undefined) { $("volRingRange").value = d.volRing; $("volRingVal").textContent = d.volRing; }

  const lanUrl = d.localIp ? `http://${d.localIp}:${d.serverPort || 8080}/?token=${encodeURIComponent(d.serverToken || "")}` : "";
  $("lanUrlText").textContent = lanUrl || "ローカルIP未取得（Wi-Fi接続を確認）";
  $("openLanBtn").onclick = () => {
    if (!lanUrl) return showToast("スマホのローカルIPがまだ取得できていません");
    window.open(lanUrl, "_blank");
  };
  $("copyLanBtn").onclick = () => {
    if (!lanUrl) return;
    navigator.clipboard.writeText(lanUrl);
    showToast("LAN接続URLをコピーしました");
  };
}

function renderAdminDevices() {
  const box = $("adminDeviceList");
  box.innerHTML = "";
  devices.forEach((d) => {
    const div = document.createElement("div");
    div.className = "item";
    div.innerHTML = `<strong>${escapeHtml(d.model || d.id)}</strong><div class="muted">IP: ${escapeHtml(d.localIp || "--")} / 電池: ${d.battery ?? "--"}% / v${escapeHtml(d.appVersion || "1.0.0")}</div>`;
    box.appendChild(div);
  });
}

// コマンド送信
async function sendCommand(type, payload = {}) {
  const d = getSelectedDevice();
  if (!currentUser || !d) return showToast("操作対象の端末を選択してください");
  await addDoc(collection(db, "users", currentUser.uid, "devices", d.id, "commands"), {
    type, payload, status: "pending", createdAt: serverTimestamp()
  });
  showToast("コマンドを送信しました！");
}

$("refreshBtn").onclick = () => sendCommand("refresh_status");
$("findStartBtn").onclick = () => sendCommand("find_device_start");
$("findStopBtn").onclick = () => sendCommand("find_device_stop");
$("sendToastBtn").onclick = () => {
  const text = $("toastMsgInput").value.trim() || "リンカードロイドからの合図！";
  sendCommand("toast_vibrate", { text });
  $("toastMsgInput").value = "";
};
$("openUrlBtn").onclick = () => {
  const url = $("remoteUrlInput").value.trim();
  if (!url) return showToast("URLを入力してください");
  sendCommand("open_url", { url });
  $("remoteUrlInput").value = "";
};
$("mediaPrevBtn").onclick = () => sendCommand("media_control", { action: "prev" });
$("mediaPlayBtn").onclick = () => sendCommand("media_control", { action: "play_pause" });
$("mediaNextBtn").onclick = () => sendCommand("media_control", { action: "next" });

$("volMediaRange").onchange = (e) => {
  $("volMediaVal").textContent = e.target.value;
  sendCommand("set_volume", { stream: "media", level: Number(e.target.value) });
};
$("volRingRange").onchange = (e) => {
  $("volRingVal").textContent = e.target.value;
  sendCommand("set_volume", { stream: "ring", level: Number(e.target.value) });
};

// クリップボード操作
$("clipSendBtn").onclick = async () => {
  const text = $("clipInput").value;
  if (!text.trim() || !currentUser) return;
  await addDoc(collection(db, "users", currentUser.uid, "clipboard"), {
    text, source: "Web", createdAt: serverTimestamp()
  });
  if (getSelectedDevice()) await sendCommand("set_clipboard", { text });
  $("clipInput").value = "";
};
$("clipReadBrowserBtn").onclick = async () => {
  try {
    $("clipInput").value = await navigator.clipboard.readText();
    showToast("貼り付けました");
  } catch { showToast("ブラウザの貼り付け権限が必要です"); }
};

// タイムライン＆クイックファイル送信
$("tlSendBtn").onclick = async () => {
  const text = $("tlInput").value.trim();
  if (!text || !currentUser) return;
  await addDoc(collection(db, "users", currentUser.uid, "timeline"), {
    text, sender: "Web", createdAt: serverTimestamp()
  });
  $("tlInput").value = "";
  showToast("タイムラインへ送信しました");
};

async function uploadSmallFile(fileInput) {
  const file = fileInput.files?.[0];
  if (!file || !currentUser) return showToast("ファイルを選択してください");
  if (file.size > 520 * 1024) return showToast("500KBを超えています。大きいファイルはLANファイルサーバーを使ってください！");
  const reader = new FileReader();
  reader.onload = async () => {
    await addDoc(collection(db, "users", currentUser.uid, "timeline"), {
      text: "", fileName: file.name, fileType: file.type, fileData: reader.result,
      sender: "Web", createdAt: serverTimestamp()
    });
    fileInput.value = "";
    showToast("ファイルをタイムラインに送信しました！");
  };
  reader.readAsDataURL(file);
}
$("tlFileBtn").onclick = () => uploadSmallFile($("tlFileInput"));
$("quickFileSendBtn").onclick = () => uploadSmallFile($("quickFileInput"));

// 最新リリース確認
async function checkLatestRelease() {
  try {
    const res = await fetch(REPO_API);
    if (!res.ok) throw new Error();
    const data = await res.json();
    const apk = (data.assets || []).find((a) => a.name.endsWith(".apk"));
    $("releaseInfo").textContent = `最新リリース: ${data.tag_name} (${new Date(data.published_at).toLocaleString("ja-JP")})`;
    if (apk) $("downloadApkBtn").href = apk.browser_download_url;
  } catch {
    $("releaseInfo").textContent = "まだAPKがリリースされていません（セル3のPush後に自動ビルドされます）";
  }
}
$("checkReleaseBtn").onclick = checkLatestRelease;

// 2段階データリセット
$("resetDataBtn").onclick = async () => {
  if ($("resetConfirmInput").value.trim() !== "RESET") {
    return showToast("確認のため RESET と入力してください");
  }
  if (!confirm("本当にすべての履歴・端末データを削除しますか？")) return;
  const uid = currentUser.uid;
  for (const col of ["clipboard", "timeline", "devices"]) {
    const snap = await getDocs(collection(db, "users", uid, col));
    for (const d of snap.docs) await deleteDoc(d.ref);
  }
  $("resetConfirmInput").value = "";
  showToast("全データをリセットしました");
};

// 管理者保存
$("adminSaveBtn").onclick = async () => {
  try {
    await setDoc(doc(db, "system", "config"), {
      notice: $("adminNoticeInput").value.trim(),
      latestVersion: $("adminVersionInput").value.trim() || "1.0.0",
      updatedAt: serverTimestamp()
    }, { merge: true });
    showToast("システム設定を保存しました！");
  } catch (e) { showToast("権限エラー: " + e.message); }
};
