import {
  APP_VERSION,
  GITHUB_REPO,
  ADMIN_EMAIL,
  auth,
  googleProvider,
  db
} from "./firebase-config.js";
import {
  onAuthStateChanged,
  signInWithEmailAndPassword,
  createUserWithEmailAndPassword,
  signInWithPopup,
  sendPasswordResetEmail,
  linkWithPopup,
  unlink,
  signOut
} from "https://www.gstatic.com/firebasejs/10.14.1/firebase-auth.js";
import {
  collection,
  doc,
  addDoc,
  setDoc,
  updateDoc,
  deleteDoc,
  getDocs,
  onSnapshot,
  query,
  orderBy,
  limit,
  serverTimestamp
} from "https://www.gstatic.com/firebasejs/10.14.1/firebase-firestore.js";

// ===== State =====
let currentUser = null;
let devices = [];
let selectedDeviceId = localStorage.getItem("ld_selected_device") || null;
let unsubDevices = null;
let unsubCmds = null;
let unsubClips = null;
let unsubTimeline = null;
let unsubSystem = null;
let pendingImageDataUrl = "";
let currentFilePath = "/";

const $ = (id) => document.getElementById(id);

// ===== Helpers =====
function showToast(msg, ms = 2800) {
  const el = $("ui-toast");
  el.textContent = msg;
  el.classList.remove("hidden");
  clearTimeout(showToast._t);
  showToast._t = setTimeout(() => el.classList.add("hidden"), ms);
}

function escapeHtml(str = "") {
  return String(str)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");
}

function linkify(str = "") {
  const escaped = escapeHtml(str);
  return escaped.replace(/(https?:\/\/[^\s<]+)/g, '<a href="$1" target="_blank" rel="noopener">$1</a>');
}

function formatTime(ts) {
  if (!ts) return "たった今";
  const d = ts.toDate ? ts.toDate() : new Date(ts);
  return d.toLocaleString("ja-JP", { month: "2-digit", day: "2-digit", hour: "2-digit", minute: "2-digit" });
}

function isDeviceOnline(dev) {
  if (!dev) return false;
  if (!dev.online) return false;
  if (!dev.lastSeen || !dev.lastSeen.toDate) return true;
  return (Date.now() - dev.lastSeen.toDate().getTime()) < 180000;
}

function getSelectedDevice() {
  return devices.find((d) => d.id === selectedDeviceId) || null;
}

// ===== Theme & PWA =====
function initTheme() {
  const saved = localStorage.getItem("ld_theme") || "dark";
  document.documentElement.setAttribute("data-theme", saved);
  $("theme-select").value = saved;
  $("theme-select").addEventListener("change", (e) => {
    const t = e.target.value;
    document.documentElement.setAttribute("data-theme", t);
    localStorage.setItem("ld_theme", t);
  });
}

if ("serviceWorker" in navigator) {
  navigator.serviceWorker.register("./sw.js").catch(() => {});
}

// ===== Navigation =====
function switchTab(tabName) {
  document.querySelectorAll(".nav-btn").forEach((b) => {
    b.classList.toggle("active", b.dataset.tab === tabName);
  });
  document.querySelectorAll(".tab-panel").forEach((p) => {
    p.classList.toggle("hidden", p.id !== `tab-${tabName}`);
  });
}
document.querySelectorAll(".nav-btn").forEach((btn) => {
  btn.addEventListener("click", () => switchTab(btn.dataset.tab));
});

// ===== Auth Actions =====
$("btn-login-email").addEventListener("click", async () => {
  $("auth-error").textContent = "";
  try {
    await signInWithEmailAndPassword(auth, $("auth-email").value.trim(), $("auth-password").value);
  } catch (e) {
    $("auth-error").textContent = "ログイン失敗: " + e.message;
  }
});

$("btn-signup-email").addEventListener("click", async () => {
  $("auth-error").textContent = "";
  try {
    await createUserWithEmailAndPassword(auth, $("auth-email").value.trim(), $("auth-password").value);
    showToast("アカウントを作成しました！");
  } catch (e) {
    $("auth-error").textContent = "新規登録失敗: " + e.message;
  }
});

$("btn-login-google").addEventListener("click", async () => {
  $("auth-error").textContent = "";
  try {
    await signInWithPopup(auth, googleProvider);
  } catch (e) {
    $("auth-error").textContent = "Googleログイン失敗: " + e.message;
  }
});

$("btn-reset-pw").addEventListener("click", async () => {
  const email = $("auth-email").value.trim();
  if (!email) {
    $("auth-error").textContent = "リセット先のメールアドレスを入力してください。";
    return;
  }
  try {
    await sendPasswordResetEmail(auth, email);
    showToast("パスワードリセットメールを送信しました。");
  } catch (e) {
    $("auth-error").textContent = "送信失敗: " + e.message;
  }
});

$("btn-logout").addEventListener("click", () => signOut(auth));

$("btn-link-google").addEventListener("click", async () => {
  if (!currentUser) return;
  try {
    await linkWithPopup(currentUser, googleProvider);
    renderAccountInfo();
    showToast("Googleアカウントを連携しました。");
  } catch (e) {
    showToast("連携エラー: " + e.message);
  }
});

$("btn-unlink-google").addEventListener("click", async () => {
  if (!currentUser) return;
  if (currentUser.providerData.length <= 1) {
    showToast("ログイン手段が1つだけのため解除できません。");
    return;
  }
  try {
    await unlink(currentUser, "google.com");
    renderAccountInfo();
    showToast("Google連携を解除しました。");
  } catch (e) {
    showToast("解除エラー: " + e.message);
  }
});

function renderAccountInfo() {
  if (!currentUser) return;
  const providers = currentUser.providerData.map((p) => p.providerId).join(", ");
  $("account-providers").textContent = `ログイン中: ${currentUser.email || currentUser.uid} / 連携プロバイダ: ${providers}`;
}

// ===== Auth State =====
onAuthStateChanged(auth, (user) => {
  cleanupListeners();
  currentUser = user;
  if (!user) {
    $("auth-view").classList.remove("hidden");
    $("app-view").classList.add("hidden");
    return;
  }
  $("auth-view").classList.add("hidden");
  $("app-view").classList.remove("hidden");
  $("user-email-label").textContent = user.email || "";
  $("current-ver-label").textContent = "v" + APP_VERSION;

  const isAdmin = Boolean(user.email && user.email.toLowerCase() === ADMIN_EMAIL);
  $("admin-badge").classList.toggle("hidden", !isAdmin);
  $("nav-admin").classList.toggle("hidden", !isAdmin);

  renderAccountInfo();
  startListeners();
  checkLatestRelease();
});

function cleanupListeners() {
  [unsubDevices, unsubCmds, unsubClips, unsubTimeline, unsubSystem].forEach((u) => {
    if (typeof u === "function") u();
  });
  unsubDevices = unsubCmds = unsubClips = unsubTimeline = unsubSystem = null;
}

// ===== Firestore Listeners =====
function startListeners() {
  const uid = currentUser.uid;

  // Devices
  unsubDevices = onSnapshot(collection(db, "users", uid, "devices"), (snap) => {
    devices = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
    if (devices.length > 0 && !devices.some((d) => d.id === selectedDeviceId)) {
      selectedDeviceId = devices[0].id;
      localStorage.setItem("ld_selected_device", selectedDeviceId);
    }
    renderDevices();
    renderDashboard();
    renderAdminDevices();
    subscribeCommands();
  });

  // Clipboard
  const clipQ = query(collection(db, "users", uid, "clipboard"), orderBy("createdAt", "desc"), limit(40));
  unsubClips = onSnapshot(clipQ, (snap) => {
    renderClipboard(snap.docs.map((d) => ({ id: d.id, ...d.data() })));
  });

  // Timeline
  const tlQ = query(collection(db, "users", uid, "timeline"), orderBy("createdAt", "desc"), limit(60));
  unsubTimeline = onSnapshot(tlQ, (snap) => {
    const items = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
    items.sort((a, b) => Number(Boolean(b.pinned)) - Number(Boolean(a.pinned)));
    renderTimeline(items);
  });

  // System Banner
  unsubSystem = onSnapshot(doc(db, "system", "config"), (snap) => {
    if (!snap.exists()) return;
    const data = snap.data();
    if (data.banner && data.banner.trim()) {
      $("system-banner-text").textContent = "📢 " + data.banner;
      $("system-banner").classList.remove("hidden");
    } else {
      $("system-banner").classList.add("hidden");
    }
    if ($("admin-banner-input")) $("admin-banner-input").value = data.banner || "";
    if ($("admin-min-version")) $("admin-min-version").value = data.recommendedVersion || APP_VERSION;
  }, () => {});
}

$("btn-close-banner").addEventListener("click", () => $("system-banner").classList.add("hidden"));

function subscribeCommands() {
  if (typeof unsubCmds === "function") unsubCmds();
  unsubCmds = null;
  if (!currentUser || !selectedDeviceId) {
    $("cmd-log-list").innerHTML = '<div class="muted">端末を選択するとコマンド履歴が表示されます。</div>';
    return;
  }
  const cmdQ = query(
    collection(db, "users", currentUser.uid, "devices", selectedDeviceId, "commands"),
    orderBy("createdAt", "desc"),
    limit(20)
  );
  unsubCmds = onSnapshot(cmdQ, (snap) => {
    const list = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
    if (list.length === 0) {
      $("cmd-log-list").innerHTML = '<div class="muted">まだコマンドは送信されていません。</div>';
      return;
    }
    $("cmd-log-list").innerHTML = list.map((c) => {
      const badgeCls = c.status === "done" ? "pill-ok" : c.status === "error" ? "pill-err" : "";
      const detail = c.result ? ` — ${escapeHtml(c.result)}` : "";
      return `
        <div class="list-row">
          <div class="list-row-content">
            <strong>${escapeHtml(c.type)}</strong>
            <span class="muted"> (${formatTime(c.createdAt)})</span>
            <div class="muted">${escapeHtml(JSON.stringify(c.payload || {}))}${detail}</div>
          </div>
          <span class="pill ${badgeCls}">${escapeHtml(c.status || "pending")}</span>
        </div>`;
    }).join("");
  });
}

// ===== Device Rendering & Actions =====
function renderDevices() {
  const wrap = $("device-list");
  if (devices.length === 0) {
    wrap.innerHTML = '<div class="muted" style="padding:8px 4px;">登録端末なし（Androidアプリでログインするか右のボタンで登録）</div>';
    $("active-device-pill").textContent = "端末未選択";
    return;
  }
  wrap.innerHTML = devices.map((d) => {
    const online = isDeviceOnline(d);
    const sel = d.id === selectedDeviceId ? "selected" : "";
    const icon = d.type === "web" ? "💻" : "📱";
    const bat = typeof d.battery === "number" ? `${d.battery}%` : "--";
    return `
      <div class="device-chip ${sel}" data-dev-id="${escapeHtml(d.id)}">
        <span class="dot ${online ? "online" : ""}"></span>
        <div>
          <div style="font-weight:700; font-size:0.9rem;">${icon} ${escapeHtml(d.name || d.model || "端末")}</div>
          <div class="muted" style="font-size:0.75rem;">${online ? "オンライン" : "オフライン"} / 🔋${bat}</div>
        </div>
      </div>`;
  }).join("");

  wrap.querySelectorAll(".device-chip").forEach((el) => {
    el.addEventListener("click", () => {
      selectedDeviceId = el.dataset.devId;
      localStorage.setItem("ld_selected_device", selectedDeviceId);
      renderDevices();
      renderDashboard();
      subscribeCommands();
    });
  });

  const active = getSelectedDevice();
  $("active-device-pill").textContent = active ? `${active.name || active.model}` : "端末未選択";
}

function renderDashboard() {
  const d = getSelectedDevice();
  if (!d) {
    $("m-battery").textContent = "--%";
    $("m-battery-bar").style.width = "0%";
    $("m-temp").textContent = "状態: -- / 温度: --℃";
    $("m-storage").textContent = "-- GB";
    $("m-ram-bar").style.width = "0%";
    $("m-ram").textContent = "RAM使用率: --%";
    $("m-wifi").textContent = "--";
    $("m-ip").textContent = "IP: --";
    $("m-model").textContent = "モデル: --";
    $("m-status").textContent = "未選択";
    $("file-server-url").textContent = "IP未取得";
    return;
  }
  const bat = typeof d.battery === "number" ? d.battery : 0;
  $("m-battery").textContent = typeof d.battery === "number" ? `${d.battery}%` : "--%";
  $("m-battery-bar").style.width = `${Math.min(100, Math.max(0, bat))}%`;
  const chg = d.charging ? "充電中⚡" : "バッテリー駆動";
  const temp = typeof d.batteryTemp === "number" ? `${d.batteryTemp.toFixed(1)}℃` : "--℃";
  $("m-temp").textContent = `状態: ${chg} / 温度: ${temp}`;

  const freeGb = typeof d.storageFreeGb === "number" ? d.storageFreeGb.toFixed(1) : "--";
  const totalGb = typeof d.storageTotalGb === "number" ? d.storageTotalGb.toFixed(1) : "--";
  $("m-storage").textContent = `空き ${freeGb} / ${totalGb} GB`;

  const ramPct = typeof d.ramUsedPct === "number" ? d.ramUsedPct : 0;
  $("m-ram-bar").style.width = `${Math.min(100, Math.max(0, ramPct))}%`;
  $("m-ram").textContent = `RAM使用率: ${typeof d.ramUsedPct === "number" ? ramPct + "%" : "--%"}`;

  $("m-wifi").textContent = d.wifiSsid || "Wi-Fi情報なし";
  const port = d.serverPort || 8080;
  $("m-ip").textContent = d.localIp ? `IP: ${d.localIp}:${port}` : "IP: 未取得";
  $("m-model").textContent = `モデル: ${d.model || "--"} (${d.os || "--"})`;

  const online = isDeviceOnline(d);
  $("m-status").textContent = online ? "🟢 オンライン" : "⚪ オフライン";
  $("file-server-url").textContent = d.localIp ? `http://${d.localIp}:${port}` : "IP未取得";
}

$("btn-register-web-device").addEventListener("click", async () => {
  if (!currentUser) return;
  let webId = localStorage.getItem("ld_web_device_id");
  if (!webId) {
    webId = "web-" + Math.random().toString(36).slice(2, 10);
    localStorage.setItem("ld_web_device_id", webId);
  }
  let batLevel = 100;
  let charging = true;
  if (navigator.getBattery) {
    try {
      const b = await navigator.getBattery();
      batLevel = Math.round(b.level * 100);
      charging = b.charging;
    } catch (_) {}
  }
  await setDoc(doc(db, "users", currentUser.uid, "devices", webId), {
    name: "このブラウザ (" + (navigator.platform || "Web") + ")",
    model: navigator.userAgent.slice(0, 40),
    os: "Web PWA",
    type: "web",
    online: true,
    battery: batLevel,
    charging,
    batteryTemp: 0,
    storageFreeGb: 0,
    storageTotalGb: 0,
    ramUsedPct: 0,
    wifiSsid: "ブラウザ接続",
    localIp: "",
    serverPort: 8080,
    appVersion: APP_VERSION,
    lastSeen: serverTimestamp()
  }, { merge: true });
  selectedDeviceId = webId;
  localStorage.setItem("ld_selected_device", webId);
  showToast("このブラウザを端末として登録しました！");
});

$("qa-rename-device").addEventListener("click", async () => {
  const d = getSelectedDevice();
  if (!d) return showToast("先に端末を選択してください。");
  const next = prompt("新しい端末名を入力してください", d.name || "");
  if (!next || !next.trim()) return;
  await updateDoc(doc(db, "users", currentUser.uid, "devices", d.id), { name: next.trim() });
  showToast("端末名を変更しました。");
});

$("qa-delete-device").addEventListener("click", async () => {
  const d = getSelectedDevice();
  if (!d) return showToast("先に端末を選択してください。");
  if (!confirm(`「${d.name || d.id}」を登録一覧から削除しますか？`)) return;
  await deleteDoc(doc(db, "users", currentUser.uid, "devices", d.id));
  showToast("端末を削除しました。");
});

// ===== Remote Commands =====
async function sendCommand(type, payload = {}) {
  if (!currentUser) return;
  const d = getSelectedDevice();
  if (!d) {
    showToast("操作対象の端末を選択してください。");
    return;
  }
  await addDoc(collection(db, "users", currentUser.uid, "devices", d.id, "commands"), {
    type,
    payload,
    status: "pending",
    result: "",
    from: "LinkerDroid Web",
    createdAt: serverTimestamp()
  });
  showToast(`コマンド送信: ${type}`);
}

$("qa-ping").addEventListener("click", () => sendCommand("ping", { t: Date.now() }));
$("qa-find").addEventListener("click", () => sendCommand("find_both", {}));
$("btn-find-both").addEventListener("click", () => sendCommand("find_both", {}));
$("btn-alarm-on").addEventListener("click", () => sendCommand("alarm_on", {}));
$("btn-alarm-off").addEventListener("click", () => sendCommand("alarm_off", {}));
$("btn-flash-on").addEventListener("click", () => sendCommand("flash_on", {}));
$("btn-flash-off").addEventListener("click", () => sendCommand("flash_off", {}));

$("btn-send-url").addEventListener("click", () => {
  const url = $("remote-url-input").value.trim();
  if (!url) return showToast("URLを入力してください。");
  sendCommand("open_url", { url });
  $("remote-url-input").value = "";
});

$("btn-media-prev").addEventListener("click", () => sendCommand("media", { action: "prev" }));
$("btn-media-play").addEventListener("click", () => sendCommand("media", { action: "play_pause" }));
$("btn-media-next").addEventListener("click", () => sendCommand("media", { action: "next" }));

["media", "ring", "alarm"].forEach((s) => {
  const slider = $(`vol-${s}`);
  const label = $(`vol-${s}-val`);
  slider.addEventListener("input", () => { label.textContent = slider.value + "%"; });
});
document.querySelectorAll(".btn-vol").forEach((btn) => {
  btn.addEventListener("click", () => {
    const stream = btn.dataset.stream;
    const level = Number($(`vol-${stream}`).value);
    sendCommand("volume", { stream, level });
  });
});

$("btn-send-toast").addEventListener("click", () => {
  const message = $("toast-msg-input").value.trim();
  if (!message) return showToast("メッセージを入力してください。");
  sendCommand("toast", { message });
  $("toast-msg-input").value = "";
});

$("btn-send-vibe").addEventListener("click", () => {
  sendCommand("vibrate", { pattern: $("vibe-pattern-select").value });
});

// ===== Local LAN File Manager =====
function getLocalBaseUrl() {
  const d = getSelectedDevice();
  if (!d || !d.localIp) return null;
  return `http://${d.localIp}:${d.serverPort || 8080}`;
}

function openLocalManager() {
  const d = getSelectedDevice();
  const base = getLocalBaseUrl();
  if (!base) return showToast("選択端末のローカルIPがまだ取得されていません。");
  const tokenParam = d.serverToken ? `?token=${encodeURIComponent(d.serverToken)}` : "";
  window.open(`${base}/${tokenParam}`, "_blank", "noopener");
}
$("qa-open-local").addEventListener("click", openLocalManager);
$("btn-open-local-manager").addEventListener("click", openLocalManager);

async function loadLocalFiles(path = "/") {
  const d = getSelectedDevice();
  const base = getLocalBaseUrl();
  if (!base) return showToast("端末のローカルIPがありません。");
  currentFilePath = path;
  $("file-current-path").textContent = path;
  $("file-list").innerHTML = '<div class="muted">読み込み中...</div>';
  try {
    const token = d.serverToken || "";
    const res = await fetch(`${base}/api/files?path=${encodeURIComponent(path)}&token=${encodeURIComponent(token)}`);
    if (!res.ok) throw new Error("HTTP " + res.status);
    const data = await res.json();
    const entries = data.items || [];
    if (entries.length === 0) {
      $("file-list").innerHTML = '<div class="muted">このフォルダは空です。</div>';
      return;
    }
    $("file-list").innerHTML = entries.map((item) => {
      const icon = item.isDir ? "📁" : "📄";
      const sizeStr = item.isDir ? "フォルダ" : `${(item.size / 1024).toFixed(1)} KB`;
      const actionBtn = item.isDir
        ? `<button class="btn btn-sub btn-sm btn-open-dir" data-path="${escapeHtml(item.path)}">開く</button>`
        : `<a class="btn btn-sm" href="${base}/api/download?path=${encodeURIComponent(item.path)}&token=${encodeURIComponent(token)}" target="_blank" rel="noopener">⬇️ DL</a>`;
      return `
        <div class="list-row">
          <div class="list-row-content">
            <strong>${icon} ${escapeHtml(item.name)}</strong>
            <div class="muted">${sizeStr}</div>
          </div>
          ${actionBtn}
        </div>`;
    }).join("");
    $("file-list").querySelectorAll(".btn-open-dir").forEach((b) => {
      b.addEventListener("click", () => loadLocalFiles(b.dataset.path));
    });
  } catch (e) {
    $("file-list").innerHTML = `
      <div class="muted">
        直接取得できませんでした（HTTPS→HTTP制限またはオフライン）。<br/>
        上の<strong>「🚀 スマホ内蔵ファイル画面を直接開く」</strong>ボタンを使用してください。
      </div>`;
  }
}

$("btn-refresh-files").addEventListener("click", () => loadLocalFiles(currentFilePath));
$("btn-file-up").addEventListener("click", () => {
  const parts = currentFilePath.split("/").filter(Boolean);
  parts.pop();
  loadLocalFiles("/" + parts.join("/"));
});

$("btn-file-upload").addEventListener("click", async () => {
  const d = getSelectedDevice();
  const base = getLocalBaseUrl();
  const files = $("file-upload-input").files;
  if (!base) return showToast("端末のローカルIPがありません。");
  if (!files || files.length === 0) return showToast("送信するファイルを選択してください。");
  const token = d.serverToken || "";
  let done = 0;
  for (const f of files) {
    $("upload-progress").textContent = `送信中 (${done + 1}/${files.length}): ${f.name}`;
    try {
      const res = await fetch(
        `${base}/api/upload?path=${encodeURIComponent(currentFilePath)}&name=${encodeURIComponent(f.name)}&token=${encodeURIComponent(token)}`,
        { method: "POST", body: f }
      );
      if (!res.ok) throw new Error("HTTP " + res.status);
      done++;
    } catch (e) {
      $("upload-progress").textContent = "送信失敗: HTTPS制限の場合は「スマホ内蔵ファイル画面を直接開く」からアップロードしてください。";
      return;
    }
  }
  $("upload-progress").textContent = `✅ ${done}件のアップロード完了！`;
  $("file-upload-input").value = "";
  loadLocalFiles(currentFilePath);
});

// ===== Clipboard =====
$("btn-clip-paste-browser").addEventListener("click", async () => {
  try {
    const txt = await navigator.clipboard.readText();
    $("clip-input").value = txt;
    showToast("クリップボードから貼り付けました。");
  } catch (e) {
    showToast("ブラウザのクリップボード読み取りが許可されませんでした。");
  }
});

$("btn-clip-send").addEventListener("click", async () => {
  const text = $("clip-input").value.trim();
  if (!text || !currentUser) return showToast("テキストを入力してください。");
  await addDoc(collection(db, "users", currentUser.uid, "clipboard"), {
    text,
    from: "Web",
    createdAt: serverTimestamp()
  });
  if (getSelectedDevice()) {
    await sendCommand("set_clipboard", { text });
  } else {
    showToast("クリップボード履歴に保存しました。");
  }
  $("clip-input").value = "";
});

$("btn-clip-clear-all").addEventListener("click", async () => {
  if (!currentUser || !confirm("クリップボード履歴をすべて削除しますか？")) return;
  const snap = await getDocs(collection(db, "users", currentUser.uid, "clipboard"));
  await Promise.all(snap.docs.map((d) => deleteDoc(d.ref)));
  showToast("クリップボード履歴を削除しました。");
});

function renderClipboard(items) {
  const el = $("clip-list");
  if (items.length === 0) {
    el.innerHTML = '<div class="muted">履歴はまだありません。</div>';
    return;
  }
  el.innerHTML = items.map((c) => `
    <div class="list-row">
      <div class="list-row-content">
        <div>${linkify(c.text)}</div>
        <div class="muted" style="margin-top:4px;">${escapeHtml(c.from || "")} · ${formatTime(c.createdAt)}</div>
      </div>
      <div class="row" style="flex-shrink:0;">
        <button class="btn btn-sub btn-sm btn-copy-clip" data-text="${escapeHtml(c.text)}">コピー</button>
        <button class="btn btn-danger btn-sm btn-del-clip" data-id="${escapeHtml(c.id)}">削除</button>
      </div>
    </div>
  `).join("");

  el.querySelectorAll(".btn-copy-clip").forEach((b) => {
    b.addEventListener("click", async () => {
      await navigator.clipboard.writeText(b.dataset.text);
      showToast("コピーしました！");
    });
  });
  el.querySelectorAll(".btn-del-clip").forEach((b) => {
    b.addEventListener("click", () => deleteDoc(doc(db, "users", currentUser.uid, "clipboard", b.dataset.id)));
  });
}

// ===== Timeline =====
function compressImageFile(file) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      const img = new Image();
      img.onload = () => {
        const maxW = 900;
        const scale = img.width > maxW ? maxW / img.width : 1;
        const canvas = document.createElement("canvas");
        canvas.width = Math.round(img.width * scale);
        canvas.height = Math.round(img.height * scale);
        canvas.getContext("2d").drawImage(img, 0, 0, canvas.width, canvas.height);
        resolve(canvas.toDataURL("image/jpeg", 0.72));
      };
      img.onerror = reject;
      img.src = reader.result;
    };
    reader.onerror = reject;
    reader.readAsDataURL(file);
  });
}

$("tl-image-input").addEventListener("change", async (e) => {
  const file = e.target.files[0];
  if (!file) {
    pendingImageDataUrl = "";
    $("tl-image-preview").classList.add("hidden");
    return;
  }
  try {
    pendingImageDataUrl = await compressImageFile(file);
    $("tl-image-preview").innerHTML = `<img src="${pendingImageDataUrl}" class="tl-img" alt="preview" />`;
    $("tl-image-preview").classList.remove("hidden");
  } catch (_) {
    showToast("画像の読み込みに失敗しました。");
  }
});

$("btn-tl-send").addEventListener("click", async () => {
  const text = $("tl-input").value.trim();
  if (!text && !pendingImageDataUrl) return showToast("テキストか画像を入力してください。");
  await addDoc(collection(db, "users", currentUser.uid, "timeline"), {
    text,
    imageData: pendingImageDataUrl,
    pinned: false,
    from: "Web",
    createdAt: serverTimestamp()
  });
  $("tl-input").value = "";
  $("tl-image-input").value = "";
  pendingImageDataUrl = "";
  $("tl-image-preview").classList.add("hidden");
  showToast("タイムラインに送信しました！");
});

function renderTimeline(items) {
  const el = $("tl-list");
  if (items.length === 0) {
    el.innerHTML = '<div class="card muted">タイムラインはまだ空です。メモやURL、画像を送ってみましょう。</div>';
    return;
  }
  el.innerHTML = items.map((t) => `
    <div class="card" style="margin-bottom:8px;">
      <div class="row" style="justify-content:space-between; margin-bottom:6px;">
        <span class="muted">${t.pinned ? "📌 ピン留め · " : ""}${escapeHtml(t.from || "")} · ${formatTime(t.createdAt)}</span>
        <div class="row">
          <button class="btn btn-sub btn-sm btn-pin-tl" data-id="${escapeHtml(t.id)}" data-pin="${t.pinned ? "1" : "0"}">${t.pinned ? "ピン解除" : "📌 ピン"}</button>
          <button class="btn btn-danger btn-sm btn-del-tl" data-id="${escapeHtml(t.id)}">削除</button>
        </div>
      </div>
      ${t.text ? `<div style="white-space:pre-wrap; word-break:break-word;">${linkify(t.text)}</div>` : ""}
      ${t.imageData ? `<img src="${t.imageData}" class="tl-img tl-zoom" alt="shared image" />` : ""}
    </div>
  `).join("");

  el.querySelectorAll(".btn-pin-tl").forEach((b) => {
    b.addEventListener("click", () => {
      updateDoc(doc(db, "users", currentUser.uid, "timeline", b.dataset.id), { pinned: b.dataset.pin !== "1" });
    });
  });
  el.querySelectorAll(".btn-del-tl").forEach((b) => {
    b.addEventListener("click", () => deleteDoc(doc(db, "users", currentUser.uid, "timeline", b.dataset.id)));
  });
  el.querySelectorAll(".tl-zoom").forEach((img) => {
    img.addEventListener("click", () => {
      $("img-modal-src").src = img.src;
      $("img-modal").classList.remove("hidden");
    });
  });
}

$("img-modal").addEventListener("click", () => $("img-modal").classList.add("hidden"));

// ===== 2-Step Data Reset =====
$("btn-reset-step1").addEventListener("click", () => $("reset-confirm-box").classList.remove("hidden"));
$("btn-reset-cancel").addEventListener("click", () => {
  $("reset-confirm-box").classList.add("hidden");
  $("reset-confirm-input").value = "";
});
$("btn-reset-execute").addEventListener("click", async () => {
  if ($("reset-confirm-input").value.trim() !== "RESET") {
    return showToast("確認のため RESET と正確に入力してください。");
  }
  const uid = currentUser.uid;
  for (const colName of ["clipboard", "timeline"]) {
    const snap = await getDocs(collection(db, "users", uid, colName));
    await Promise.all(snap.docs.map((d) => deleteDoc(d.ref)));
  }
  const devSnap = await getDocs(collection(db, "users", uid, "devices"));
  for (const devDoc of devSnap.docs) {
    const cmdSnap = await getDocs(collection(db, "users", uid, "devices", devDoc.id, "commands"));
    await Promise.all(cmdSnap.docs.map((c) => deleteDoc(c.ref)));
    await deleteDoc(devDoc.ref);
  }
  $("reset-confirm-box").classList.add("hidden");
  $("reset-confirm-input").value = "";
  showToast("すべてのクラウドデータを初期化しました。");
});

// ===== GitHub Releases Update Checker =====
async function checkLatestRelease() {
  const infoEl = $("latest-release-info");
  const dlBtn = $("btn-download-apk");
  infoEl.textContent = "GitHub Releases を確認中...";
  dlBtn.classList.add("hidden");
  try {
    const res = await fetch(`https://api.github.com/repos/${GITHUB_REPO}/releases/latest`, {
      headers: { Accept: "application/vnd.github+json" }
    });
    if (res.status === 404) {
      infoEl.textContent = "まだAPKリリースは公開されていません（セル3で自動ビルドするとここに表示されます）。";
      return;
    }
    if (!res.ok) throw new Error("HTTP " + res.status);
    const rel = await res.json();
    const apk = (rel.assets || []).find((a) => a.name.endsWith(".apk"));
    infoEl.textContent = `最新リリース: ${rel.tag_name} (${rel.name || "LinkerDroid"})`;
    if (apk) {
      dlBtn.href = apk.browser_download_url;
      dlBtn.textContent = `⬇️ ${apk.name} をダウンロード`;
      dlBtn.classList.remove("hidden");
    }
  } catch (e) {
    infoEl.textContent = "リリース確認に失敗しました（通信状況またはAPI制限を確認してください）。";
  }
}
$("btn-check-update").addEventListener("click", checkLatestRelease);

// ===== Admin Panel =====
$("btn-admin-save-config").addEventListener("click", async () => {
  try {
    await setDoc(doc(db, "system", "config"), {
      banner: $("admin-banner-input").value.trim(),
      recommendedVersion: $("admin-min-version").value.trim() || APP_VERSION,
      updatedBy: currentUser.email,
      updatedAt: serverTimestamp()
    }, { merge: true });
    showToast("システム設定を保存・配信しました！");
  } catch (e) {
    showToast("保存エラー（管理者メールとルールを確認）: " + e.message);
  }
});

$("btn-admin-diag").addEventListener("click", async () => {
  const report = {
    webVersion: APP_VERSION,
    uid: currentUser?.uid,
    email: currentUser?.email,
    isAdmin: currentUser?.email?.toLowerCase() === ADMIN_EMAIL,
    deviceCount: devices.length,
    onlineDevices: devices.filter(isDeviceOnline).length,
    checkedAt: new Date().toISOString()
  };
  $("admin-diag-out").textContent = JSON.stringify(report, null, 2);
});

function renderAdminDevices() {
  const el = $("admin-devices-table");
  if (!el) return;
  if (devices.length === 0) {
    el.innerHTML = '<div class="muted">登録端末なし</div>';
    return;
  }
  el.innerHTML = devices.map((d) => `
    <div class="list-row">
      <div class="list-row-content">
        <strong>${escapeHtml(d.name || d.id)}</strong> (${escapeHtml(d.model || "-")})
        <div class="muted">ID: ${escapeHtml(d.id)} / IP: ${escapeHtml(d.localIp || "-")} / Ver: ${escapeHtml(d.appVersion || "-")} / 最終同期: ${formatTime(d.lastSeen)}</div>
      </div>
      <span class="pill ${isDeviceOnline(d) ? "pill-ok" : ""}">${isDeviceOnline(d) ? "ONLINE" : "OFFLINE"}</span>
    </div>
  `).join("");
}

initTheme();
