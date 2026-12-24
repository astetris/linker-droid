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

if ("serviceWorker" in navigator) navigator.serviceWorker.register("./sw.js?v=1.5.0").catch(() => {});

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
let camLiveTimer = null, lastNotifId = null;

// WebRTC 状態
let webRtcPc = null, webRtcDc = null, webRtcUnsubs = [], statsTimer = null;
let prevBytes = 0, prevStatsTs = 0;

function clearAllUnsubs() {
  unsubs.forEach((f) => f && f()); unsubs = [];
  deviceUnsubs.forEach((f) => f && f()); deviceUnsubs = [];
  stopCamLive(); stopWebRtcViewer();
}

document.querySelectorAll(".tab-btn").forEach((btn) => {
  btn.onclick = () => {
    document.querySelectorAll(".tab-btn").forEach((b) => b.classList.remove("active"));
    document.querySelectorAll(".tab-panel").forEach((p) => p.classList.add("hidden"));
    btn.classList.add("active");
    $("tab-" + btn.dataset.tab).classList.remove("hidden");
    if (btn.dataset.tab !== "camera") stopCamLive();
    if (btn.dataset.tab !== "remote") stopWebRtcViewer();
  };
});

// Auth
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
    $("adminVersionInput").value = d.latestVersion || "1.5.0";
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

  const remoteOk = d.remoteControlReady ?? d.accessibilityEnabled ?? false;
  $("stRemoteCaps").textContent = `共有:${d.screenSharing ? "🟢ON" : "⚪OFF"} / 遠隔タッチ:${remoteOk ? "🟢ON" : "⚪OFF"}`;
  const pg = $("stPermGrid");
  if (pg) {
    const ok = (v) => v ? "🟢許可" : "⚪未許可";
    const viewRow = d.isBeingViewed ? `<div style="color:var(--danger);font-weight:700">🔴 アクセス中: ${escapeHtml(d.activeViewerName || "別端末")} (${escapeHtml(d.activeSessionMode || "")})</div>` : "";
    pg.innerHTML = `${viewRow}<div><strong>🔐 相手スマホの許可状況</strong></div>`
      + `<div>👆 遠隔タッチ: ${ok(remoteOk)} / 相手許可SW: ${d.hostAllowRemote === false ? "⚪OFF" : "🟢ON"}</div>`
      + `<div>🎤 マイク: ${ok(d.permMic)} / 📷 カメラ: ${ok(d.permCamera)} / 🔊 BGM: ${d.hostBgmEnabled === false ? "⚪OFF" : "🟢ON"}</div>`
      + `<div>🔔 通知連携: ${ok(d.permNotifListener)} / 📁 全ファイル: ${ok(d.permStorage)}</div>`;
  }

  if (d.volMediaMax) $("volMediaRange").max = d.volMediaMax;
  if (d.volMedia !== undefined) { $("volMediaRange").value = d.volMedia; $("volMediaVal").textContent = d.volMedia; }
  if (d.volRingMax) $("volRingRange").max = d.volRingMax;
  if (d.volRing !== undefined) { $("volRingRange").value = d.volRing; $("volRingVal").textContent = d.volRing; }

  const lanUrl = d.localIp ? `http://${d.localIp}:${d.serverPort || 8080}/?token=${encodeURIComponent(d.serverToken || "")}` : "";
  $("lanUrlText").textContent = lanUrl || "ローカルIP未取得";
  $("openLanBtn").onclick = () => lanUrl ? window.open(lanUrl, "_blank") : showToast("IP未取得");
  $("copyLanBtn").onclick = () => { if (lanUrl) { navigator.clipboard.writeText(lanUrl); showToast("コピーしました"); } };
}

// ===== WebRTC v1.3.1 画面共有＆DataChannel操作 =====
function stopWebRtcViewer() {
  if (statsTimer) { clearInterval(statsTimer); statsTimer = null; }
  webRtcUnsubs.forEach((fn) => fn && fn()); webRtcUnsubs = [];
  if (webRtcDc) { try { webRtcDc.close(); } catch {} webRtcDc = null; }
  if (webRtcPc) { try { webRtcPc.close(); } catch {} webRtcPc = null; }
  const v = $("remoteVideo");
  if (v) { v.srcObject = null; v.classList.add("hidden"); }
  $("videoPlaceholder").classList.remove("hidden");
  $("rtcHud").textContent = "⚪ 未接続";
}

function sendWebRtcControl(dcObj, fsType, fsPayload) {
  if (webRtcDc && webRtcDc.readyState === "open") {
    webRtcDc.send(JSON.stringify(dcObj));
    return;
  }
  if (fsType) sendCommand(fsType, fsPayload, true);
}

async function startWebRtcViewer() {
  stopWebRtcViewer();
  const d = getSelectedDevice();
  if (!d || !currentUser) return showToast("端末を選択してください");

  $("rtcHud").textContent = "🔄 WebRTC P2P接続中...";
  $("videoPlaceholder").textContent = "WebRTC 映像ストリームを確立しています...";

  const sessionId = "w_" + Date.now();
  const sessionRef = doc(db, "users", currentUser.uid, "devices", d.id, "webrtc", sessionId);

  const pc = new RTCPeerConnection({
    iceServers: [
      { urls: "stun:stun.l.google.com:19302" },
      { urls: "stun:stun1.l.google.com:19302" },
      { urls: "stun:stun2.l.google.com:19302" }
    ]
  });
  webRtcPc = pc;
  pc.addTransceiver("video", { direction: "recvonly" });
  webRtcDc = pc.createDataChannel("control", { ordered: true });

  pc.ontrack = (ev) => {
    const v = $("remoteVideo");
    const stream = (ev.streams && ev.streams[0]) ? ev.streams[0] : new MediaStream([ev.track]);
    v.srcObject = stream;
    v.classList.remove("hidden");
    $("videoPlaceholder").classList.add("hidden");
    v.play().catch(() => {});
    $("rtcHud").textContent = "🟢 映像受信開始...";
  };

  pc.onicecandidate = (ev) => {
    if (ev.candidate) {
      addDoc(collection(sessionRef, "viewerCandidates"), {
        sdpMid: ev.candidate.sdpMid, sdpMLineIndex: ev.candidate.sdpMLineIndex, candidate: ev.candidate.candidate
      });
    }
  };

  pc.oniceconnectionstatechange = () => {
    if (pc.iceConnectionState === "connected" || pc.iceConnectionState === "completed") {
      prevBytes = 0; prevStatsTs = 0;
      if (statsTimer) clearInterval(statsTimer);
      statsTimer = setInterval(async () => {
        if (!webRtcPc) return;
        const stats = await webRtcPc.getStats();
        stats.forEach((st) => {
          if (st.type === "inbound-rtp" && (st.kind === "video" || st.mediaType === "video")) {
            const now = Date.now();
            let mbps = 0;
            if (prevStatsTs > 0 && now > prevStatsTs && st.bytesReceived >= prevBytes) {
              mbps = ((st.bytesReceived - prevBytes) * 8) / ((now - prevStatsTs) * 1000);
            }
            prevBytes = st.bytesReceived || 0;
            prevStatsTs = now;
            const w = st.frameWidth || $("remoteVideo").videoWidth || 0;
            const h = st.frameHeight || $("remoteVideo").videoHeight || 0;
            const fps = Math.round(st.framesPerSecond || 0);
            if (w > 0) $("rtcHud").textContent = `🟢 ${w}x${h} | ${fps}fps | ${mbps.toFixed(1)}Mbps`;
          }
        });
      }, 1000);
    } else if (pc.iceConnectionState === "failed") {
      $("rtcHud").textContent = "🔴 接続失敗（再接続を押してください）";
    }
  };

  const offer = await pc.createOffer();
  await pc.setLocalDescription(offer);
  await setDoc(sessionRef, { offer: { type: offer.type, sdp: offer.sdp }, status: "offering", createdAt: serverTimestamp() });
  await sendCommand("webrtc_join", { sessionId, priority: $("rtcPriority").value, shortSide: Number($("rtcRes").value), fps: Number($("rtcFps").value) }, true);

  let applied = false;
  webRtcUnsubs.push(onSnapshot(sessionRef, async (snap) => {
    if (!snap.exists()) return;
    const data = snap.data();
    if (data.status === "screen_share_off") {
      $("rtcHud").textContent = "⚪ 相手の画面共有がOFFです";
      $("videoPlaceholder").textContent = "操作されるスマホ側で「🖥️ 画面共有ON」にしてからもう一度接続してください";
      return;
    }
    if (!applied && data.answer?.sdp) {
      applied = true;
      await pc.setRemoteDescription(new RTCSessionDescription(data.answer));
    }
  }));

  webRtcUnsubs.push(onSnapshot(collection(sessionRef, "hostCandidates"), (snap) => {
    snap.docChanges().forEach((chg) => {
      if (chg.type === "added") {
        const c = chg.doc.data();
        pc.addIceCandidate(new RTCIceCandidate({ sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex, candidate: c.candidate })).catch(() => {});
      }
    });
  }));
}

$("webRtcStartBtn").onclick = startWebRtcViewer;
$("webRtcStopBtn").onclick = stopWebRtcViewer;
document.querySelectorAll(".web-pre").forEach((btn) => {
  btn.onclick = () => {
    $("rtcPriority").value = btn.dataset.p;
    $("rtcRes").value = btn.dataset.r;
    $("rtcFps").value = btn.dataset.f;
    showToast(`プリセット選択: ${btn.textContent}（「接続」を押して開始）`);
  };
});
$("webNavWake").onclick = () => {
  sendWebRtcControl({ type: "wake" }, "wake_screen", {});
  showToast("画面点灯コマンドを送信しました");
};
document.querySelectorAll(".nav-btn").forEach((b) => {
  b.onclick = () => {
    const action = b.dataset.key;
    sendWebRtcControl({ type: "nav", action }, "remote_nav", { action });
    showToast(`操作送信: ${b.textContent}`);
  };
});
$("remoteTextBtn").onclick = () => {
  const text = $("remoteTextInput").value;
  if (!text) return;
  sendWebRtcControl({ type: "text", text }, "remote_text", { text });
  $("remoteTextInput").value = "";
  showToast("文字を送信しました");
};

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
    sendWebRtcControl({ type: "tap", x: vu.x, y: vu.y }, "remote_tap", { x: vu.x, y: vu.y });
  } else {
    const dur = Math.min(900, Math.max(80, vu.t - vd.t));
    sendWebRtcControl({ type: "swipe", x1: vd.x, y1: vd.y, x2: vu.x, y2: vu.y, duration: dur }, "remote_swipe", { x1: vd.x, y1: vd.y, x2: vu.x, y2: vu.y, duration: dur });
  }
  vd = null;
});

// ===== 通知・アプリ・カメラ・その他 =====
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
  try { await setDoc(doc(db, "system", "config"), { notice: $("adminNoticeInput").value.trim(), latestVersion: $("adminVersionInput").value.trim() || "1.5.0", updatedAt: serverTimestamp() }, { merge: true }); showToast("保存しました"); }
  catch (e) { showToast("権限エラー: " + e.message); }
};


// ===== v1.4.1 Web版（BGM高音質分離・カメラ/マイク再ネゴシエーション対応） =====
let webBgmOn = true, webMicOn = false, webCamOn = false;
let webViewOnly = false, webHostAllowsRemote = true, webHostNeedsVoice = false;
let webBgmDc = null, webAudioCtx = null, webNextPlayTime = 0;
let webLocalStream = null, webCamSender = null, webMicSender = null, webOwnVoiceActive = false;

function refreshWebCallUi() {
  const bBgm = $("webBgmToggle"), bMic = $("webMicToggle"), bCam = $("webCamToggle");
  if (bBgm) bBgm.textContent = webBgmOn ? "🔊 BGM:ON" : "🔇 BGM:OFF";
  if (bMic) bMic.textContent = webMicOn ? "🎤 マイク:ON" : "🎤 マイク:OFF";
  if (bCam) bCam.textContent = webCamOn ? "📷 カメラ:ON" : "📷 カメラ:OFF";
  const area = $("webRemoteControlArea");
  if (area) area.classList.toggle("hidden", webViewOnly || !webHostAllowsRemote);
}

function playBgmPcmChunk(arrayBuf) {
  if (!webBgmOn || !arrayBuf || arrayBuf.byteLength < 2) return;
  if (!webAudioCtx) {
    const AC = window.AudioContext || window.webkitAudioContext;
    webAudioCtx = new AC({ sampleRate: 32000 });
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
}

async function startWebRtcViewerV14() {
  stopWebRtcViewer();
  webLocalStream?.getTracks().forEach((t) => t.stop());
  webLocalStream = null; webCamSender = null; webMicSender = null; webBgmDc = null;
  if ($("hostCamVideo")) { $("hostCamVideo").srcObject = null; $("hostCamVideo").classList.add("hidden"); }

  const d = getSelectedDevice();
  if (!d || !currentUser) return showToast("端末を選択してください");

  webViewOnly = ($("rtcViewOnly")?.value === "view");
  const wantVoice = webMicOn || webHostNeedsVoice;
  webOwnVoiceActive = wantVoice;
  refreshWebCallUi();

  if (webBgmOn && !webAudioCtx) {
    const AC = window.AudioContext || window.webkitAudioContext;
    webAudioCtx = new AC({ sampleRate: 32000 });
  }
  webAudioCtx?.resume().catch(() => {});

  $("rtcHud").textContent = "🔄 WebRTC 接続中...";
  $("videoPlaceholder").textContent = "映像・音声ストリームを確立しています...";

  const sessionId = "w_" + Date.now();
  const sessionRef = doc(db, "users", currentUser.uid, "devices", d.id, "webrtc", sessionId);

  const pc = new RTCPeerConnection({
    iceServers: [
      { urls: "stun:stun.l.google.com:19302" },
      { urls: "stun:stun1.l.google.com:19302" },
      { urls: "stun:stun2.l.google.com:19302" }
    ]
  });
  webRtcPc = pc;

  // 0: 相手画面 (recvonly)
  pc.addTransceiver("video", { direction: "recvonly" });

  // 1: 双方向カメラ（ON時のみOffer前にトラック取得してsendrecv確定）
  if (webCamOn) {
    try {
      const s = await navigator.mediaDevices.getUserMedia({ video: { width: 480, height: 640 } });
      webLocalStream = webLocalStream || new MediaStream();
      const vt = s.getVideoTracks()[0];
      webLocalStream.addTrack(vt);
      const camTr = pc.addTransceiver(vt, { direction: "sendrecv" });
      webCamSender = camTr.sender;
    } catch (e) {
      webCamOn = false; refreshWebCallUi();
      showToast("カメラ許可エラー: " + e.message);
      webCamSender = pc.addTransceiver("video", { direction: "recvonly" }).sender;
    }
  } else {
    webCamSender = pc.addTransceiver("video", { direction: "recvonly" }).sender;
  }

  // 2: 双方向マイク（通話OFF時はinactiveにしてBGM高音質＆通話競合回避）
  if (wantVoice) {
    if (webMicOn) {
      try {
        const s = await navigator.mediaDevices.getUserMedia({ audio: true });
        webLocalStream = webLocalStream || new MediaStream();
        const at = s.getAudioTracks()[0];
        webLocalStream.addTrack(at);
        webMicSender = pc.addTransceiver(at, { direction: "sendrecv" }).sender;
      } catch (e) {
        webMicOn = false; refreshWebCallUi();
        showToast("マイク許可エラー: " + e.message);
        webMicSender = pc.addTransceiver("audio", { direction: "recvonly" }).sender;
      }
    } else {
      webMicSender = pc.addTransceiver("audio", { direction: "recvonly" }).sender;
    }
  } else {
    webMicSender = pc.addTransceiver("audio", { direction: "inactive" }).sender;
  }

  webRtcDc = pc.createDataChannel("control", { ordered: true });
  webRtcDc.onopen = () => {
    sendWebRtcControl({ type: "bgm_pref", enabled: webBgmOn }, null, {});
    sendWebRtcControl({ type: "viewer_cam", enabled: webCamOn }, null, {});
  };
  webRtcDc.onmessage = (ev) => {
    try {
      const msg = JSON.parse(ev.data);
      if (msg.type === "host_remote_allowed") {
        webHostAllowsRemote = !!msg.enabled;
        refreshWebCallUi();
      } else if (msg.type === "host_cam") {
        $("hostCamVideo")?.classList.toggle("hidden", !msg.enabled);
      } else if (msg.type === "vol_state") { showToast(`🔊 相手音量: ${msg.cur} / ${msg.max}`); } else if (msg.type === "host_mic_off") {
        webHostNeedsVoice = false;
        if (!webMicOn && webOwnVoiceActive) startWebRtcViewerV14();
      } else if (msg.type === "renegotiate") {
        if (msg.reason === "host_mic") webHostNeedsVoice = true;
        if (msg.reason === "host_voice_off") webHostNeedsVoice = false;
        startWebRtcViewerV14();
      }
    } catch {}
  };

  webBgmDc = pc.createDataChannel("bgm", { ordered: false, maxRetransmits: 0 });
  webBgmDc.binaryType = "arraybuffer";
  webBgmDc.onmessage = (ev) => {
    if (ev.data instanceof ArrayBuffer) playBgmPcmChunk(ev.data);
    else if (ev.data instanceof Blob) ev.data.arrayBuffer().then(playBgmPcmChunk);
  };

  let gotScreen = false;
  pc.ontrack = (ev) => {
    const stream = (ev.streams && ev.streams[0]) ? ev.streams[0] : new MediaStream([ev.track]);
    if (ev.track.kind === "audio") {
      const aud = $("remoteVoiceAudio");
      if (aud) { aud.srcObject = stream; aud.play().catch(() => {}); }
    } else if (ev.track.kind === "video") {
      const videoTrs = pc.getTransceivers().filter((t) => t.receiver?.track?.kind === "video");
      const idx = videoTrs.indexOf(ev.transceiver);
      if (idx === 0 || (idx === -1 && !gotScreen)) {
        gotScreen = true;
        const v = $("remoteVideo");
        v.srcObject = stream; v.classList.remove("hidden");
        $("videoPlaceholder").classList.add("hidden");
        v.play().catch(() => {});
      } else {
        const cv = $("hostCamVideo");
        if (cv) { cv.srcObject = stream; cv.play().catch(() => {}); }
      }
    }
  };

  pc.onicecandidate = (ev) => {
    if (ev.candidate) {
      addDoc(collection(sessionRef, "viewerCandidates"), {
        sdpMid: ev.candidate.sdpMid, sdpMLineIndex: ev.candidate.sdpMLineIndex, candidate: ev.candidate.candidate
      });
    }
  };

  pc.oniceconnectionstatechange = () => {
    if (pc.iceConnectionState === "connected" || pc.iceConnectionState === "completed") {
      prevBytes = 0; prevStatsTs = 0;
      if (statsTimer) clearInterval(statsTimer);
      statsTimer = setInterval(async () => {
        if (!webRtcPc) return;
        const stats = await webRtcPc.getStats();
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
          const tag = (webViewOnly || !webHostAllowsRemote) ? "👀" : "🎮";
          $("rtcHud").textContent = `${tag} ${best.frameWidth}x${best.frameHeight} | ${Math.round(best.framesPerSecond || 0)}fps | ${mbps.toFixed(1)}Mbps`;
        }
      }, 1000);
    } else if (pc.iceConnectionState === "failed") {
      $("rtcHud").textContent = "🔴 接続失敗（再接続を押してください）";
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
    wantBgm: webBgmOn,
    wantVoice
  }, true);

  let applied = false;
  webRtcUnsubs.push(onSnapshot(sessionRef, async (snap) => {
    if (!snap.exists()) return;
    const data = snap.data();
    if (data.status === "screen_share_off") {
      $("rtcHud").textContent = "⚪ 相手の画面共有がOFFです";
      return;
    }
    if (!applied && data.answer?.sdp) {
      applied = true;
      await pc.setRemoteDescription(new RTCSessionDescription(data.answer));
    }
  }));

  webRtcUnsubs.push(onSnapshot(collection(sessionRef, "hostCandidates"), (snap) => {
    snap.docChanges().forEach((chg) => {
      if (chg.type === "added") {
        const c = chg.doc.data();
        pc.addIceCandidate(new RTCIceCandidate({ sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex, candidate: c.candidate })).catch(() => {});
      }
    });
  }));
}

$("webRtcStartBtn").onclick = () => { webHostNeedsVoice = false; startWebRtcViewerV14(); };
$("rtcViewOnly").onchange = (e) => { webViewOnly = (e.target.value === "view"); refreshWebCallUi(); };
$("webBgmToggle").onclick = () => {
  webBgmOn = !webBgmOn;
  sendWebRtcControl({ type: "bgm_pref", enabled: webBgmOn }, null, {});
  refreshWebCallUi();
};
$("webMicToggle").onclick = () => {
  webMicOn = !webMicOn;
  refreshWebCallUi();
  if (webRtcPc) startWebRtcViewerV14();
};
$("webCamToggle").onclick = async () => {
  webCamOn = !webCamOn;
  refreshWebCallUi();
  if (webRtcPc) {
    if (webCamOn) startWebRtcViewerV14();
    else {
      webLocalStream?.getVideoTracks().forEach((t) => { t.stop(); webLocalStream.removeTrack(t); });
      if (webCamSender) await webCamSender.replaceTrack(null);
      sendWebRtcControl({ type: "viewer_cam", enabled: false }, null, {});
    }
  }
};

const _origSendCtrl = sendWebRtcControl;
sendWebRtcControl = (dcObj, fsType, fsPayload) => {
  if ((webViewOnly || !webHostAllowsRemote) && ["tap", "swipe", "nav", "text"].includes(dcObj?.type)) return;
  _origSendCtrl(dcObj, fsType, fsPayload);
};
refreshWebCallUi();

// ===== v1.4.5 音量ボタン＆全画面対応 =====
if ($("webVolDown")) $("webVolDown").onclick = () => sendWebRtcControl({ type: "vol", dir: "down" }, "adjust_volume", { dir: "down" });
if ($("webVolUp")) $("webVolUp").onclick = () => sendWebRtcControl({ type: "vol", dir: "up" }, "adjust_volume", { dir: "up" });
if ($("webFullscreenBtn")) $("webFullscreenBtn").onclick = () => {
  const stage = $("webScreenStage") || $("remoteVideo");
  if (!stage) return;
  if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
  else if (stage.requestFullscreen) stage.requestFullscreen().catch(() => {});
  else if (stage.webkitRequestFullscreen) stage.webkitRequestFullscreen();
};
// ===== v1.5.0 Web/iOS Safari 通話・ビデ通・アクセス通知対応 =====
let webBgmOn = true, webMicOn = false, webCamOn = false;
let webCamFacing = "user";
let webSessionMode = "screen"; // "screen" | "voice_call" | "video_call"
let webActiveSessionId = "";
let webViewOnly = false, webHostAllowsRemote = true;
let webHostNeedsVoice = false, webHostNeedsCam = false;
let webBgmDc = null, webAudioCtx = null, webNextPlayTime = 0;
let webMicTrack = null, webCamTrack = null, webCamSender = null, webMicSender = null;

function detectViewerLabel() {
  const ua = navigator.userAgent || "";
  if (/iPhone/i.test(ua)) return "iPhone (Safari)";
  if (/iPad/i.test(ua)) return "iPad (Safari)";
  if (/Android/i.test(ua)) return "Android Web";
  return "PC Web";
}

function refreshWebCallUi() {
  const bBgm = $("webBgmToggle"), bMic = $("webMicToggle"), bCam = $("webCamToggle"), bFlip = $("webCamFlipBtn");
  if (bBgm) bBgm.textContent = webBgmOn ? "🔊 BGM:ON" : "🔇 BGM:OFF";
  if (bMic) bMic.textContent = webMicOn ? "🎤 マイク:ON" : "🎤 マイク:OFF";
  if (bCam) bCam.textContent = webCamOn ? "📷 カメラ:ON" : "📷 カメラ:OFF";
  if (bFlip) bFlip.classList.toggle("hidden", !webCamOn);
  const area = $("webRemoteControlArea");
  const isCall = (webSessionMode === "voice_call" || webSessionMode === "video_call");
  if (area) area.classList.toggle("hidden", isCall || webViewOnly || !webHostAllowsRemote);

  const myCam = $("myCamVideo");
  if (myCam) {
    if (webCamOn && webCamTrack && webCamTrack.readyState === "live") {
      if (!myCam.srcObject) myCam.srcObject = new MediaStream([webCamTrack]);
      myCam.classList.remove("hidden");
      myCam.play().catch(() => {});
    } else {
      myCam.srcObject = null;
      myCam.classList.add("hidden");
    }
  }
}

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
  if (!webBgmOn || webSessionMode !== "screen" || !arrayBuf || arrayBuf.byteLength < 2) return;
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

function notifyWebLeave() {
  if (webActiveSessionId) {
    try { sendWebRtcControl({ type: "bye" }, null, {}); } catch {}
    sendCommand("webrtc_leave", { sessionId: webActiveSessionId }, true);
    webActiveSessionId = "";
  }
}

async function startWebRtcViewerV15(mode = webSessionMode) {
  webSessionMode = mode;
  notifyWebLeave();
  stopWebRtcViewer();
  webCamSender = null; webMicSender = null; webBgmDc = null;
  if ($("hostCamVideo")) { $("hostCamVideo").srcObject = null; $("hostCamVideo").classList.add("hidden"); }

  const d = getSelectedDevice();
  if (!d || !currentUser) return showToast("端末を選択してください");

  const isCall = (mode === "voice_call" || mode === "video_call");
  webViewOnly = isCall ? true : ($("rtcViewOnly")?.value === "view");
  const wantVoice = isCall || webMicOn || webHostNeedsVoice;
  const wantCam = (mode === "video_call") || webCamOn || webHostNeedsCam;
  refreshWebCallUi();

  $("rtcHud").textContent = mode === "voice_call" ? "📞 音声通話発信中..." : mode === "video_call" ? "📹 ビデオ通話発信中..." : "🔄 画面共有接続中...";
  $("videoPlaceholder").textContent = isCall ? "相手スマホへ通話を接続しています..." : "映像・音声ストリームを確立しています...";

  const sessionId = "w_" + Date.now();
  webActiveSessionId = sessionId;
  const sessionRef = doc(db, "users", currentUser.uid, "devices", d.id, "webrtc", sessionId);

  const pc = new RTCPeerConnection({
    iceServers: [
      { urls: "stun:stun.l.google.com:19302" },
      { urls: "stun:stun1.l.google.com:19302" },
      { urls: "stun:stun2.l.google.com:19302" }
    ]
  });
  webRtcPc = pc;

  if (!isCall) {
    pc.addTransceiver("video", { direction: "recvonly" });
  }

  if (wantCam) {
    if (webCamOn && webCamTrack && webCamTrack.readyState === "live") {
      webCamSender = pc.addTrack(webCamTrack, new MediaStream([webCamTrack]));
    } else {
      webCamSender = pc.addTransceiver("video", { direction: "recvonly" }).sender;
    }
  }

  if (wantVoice) {
    if (webMicOn && webMicTrack && webMicTrack.readyState === "live") {
      webMicSender = pc.addTrack(webMicTrack, new MediaStream([webMicTrack]));
    } else {
      webMicSender = pc.addTransceiver("audio", { direction: "recvonly" }).sender;
    }
  }

  webRtcDc = pc.createDataChannel("control", { ordered: true });
  webRtcDc.onopen = () => {
    sendWebRtcControl({ type: "bgm_pref", enabled: !isCall && webBgmOn }, null, {});
    sendWebRtcControl({ type: "viewer_cam", enabled: webCamOn && !!webCamTrack }, null, {});
  };
  webRtcDc.onmessage = (ev) => {
    try {
      const msg = JSON.parse(ev.data);
      if (msg.type === "host_kick") {
        showToast("⛔ 相手側で接続が終了されました");
        stopWebRtcViewer(); stopWebLocalTracks();
        webActiveSessionId = "";
      } else if (msg.type === "host_remote_allowed") {
        webHostAllowsRemote = !!msg.enabled; refreshWebCallUi();
      } else if (msg.type === "host_cam") {
        if (!msg.enabled) webHostNeedsCam = false;
        if (!isCall) $("hostCamVideo")?.classList.toggle("hidden", !msg.enabled);
      } else if (msg.type === "host_mic_off") {
        webHostNeedsVoice = false;
        if (!webMicOn && !isCall) startWebRtcViewerV15("screen");
      } else if (msg.type === "renegotiate") {
        if (msg.reason === "host_mic") webHostNeedsVoice = true;
        if (msg.reason === "host_cam") webHostNeedsCam = true;
        if (msg.reason === "host_voice_off") webHostNeedsVoice = false;
        startWebRtcViewerV15(webSessionMode);
      }
    } catch {}
  };

  if (!isCall) {
    webBgmDc = pc.createDataChannel("bgm", { ordered: false, maxRetransmits: 0 });
    webBgmDc.binaryType = "arraybuffer";
    webBgmDc.onmessage = (ev) => {
      if (ev.data instanceof ArrayBuffer) playBgmPcmChunk(ev.data);
      else if (ev.data instanceof Blob) ev.data.arrayBuffer().then(playBgmPcmChunk);
    };
  }

  let gotMainVideo = false;
  pc.ontrack = (ev) => {
    const mid = ev.transceiver?.mid;
    const stream = (ev.streams && ev.streams[0]) ? ev.streams[0] : new MediaStream([ev.track]);
    if (ev.track.kind === "audio") {
      const aud = $("remoteVoiceAudio");
      if (aud) { aud.srcObject = stream; aud.muted = false; aud.volume = 1.0; aud.play().catch(() => {}); }
    } else if (ev.track.kind === "video") {
      if (isCall || mid === "0" || (!mid && !gotMainVideo)) {
        gotMainVideo = true;
        const v = $("remoteVideo");
        v.srcObject = stream; v.classList.remove("hidden");
        $("videoPlaceholder").classList.add("hidden");
        v.play().catch(() => {});
      } else {
        const cv = $("hostCamVideo");
        if (cv) { cv.srcObject = stream; cv.classList.remove("hidden"); cv.play().catch(() => {}); }
      }
    }
  };

  pc.onicecandidate = (ev) => {
    if (ev.candidate) {
      addDoc(collection(sessionRef, "viewerCandidates"), {
        sdpMid: ev.candidate.sdpMid, sdpMLineIndex: ev.candidate.sdpMLineIndex, candidate: ev.candidate.candidate
      });
    }
  };

  let callStartTs = 0;
  pc.oniceconnectionstatechange = () => {
    if (pc.iceConnectionState === "connected" || pc.iceConnectionState === "completed") {
      callStartTs = Date.now();
      prevBytes = 0; prevStatsTs = 0;
      if (mode === "voice_call") {
        $("videoPlaceholder").textContent = "📞 音声通話中（ミュートや切断は上のボタンから操作できます）";
      }
      if (statsTimer) clearInterval(statsTimer);
      statsTimer = setInterval(async () => {
        if (!webRtcPc) return;
        if (mode === "voice_call") {
          const sec = Math.floor((Date.now() - callStartTs) / 1000);
          const mm = String(Math.floor(sec / 60)).padStart(2, "0");
          const ss = String(sec % 60).padStart(2, "0");
          $("rtcHud").textContent = `📞 音声通話中 ${mm}:${ss}`;
          return;
        }
        const stats = await webRtcPc.getStats();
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
          const tag = mode === "video_call" ? "📹" : ((webViewOnly || !webHostAllowsRemote) ? "👀" : "🎮");
          $("rtcHud").textContent = `${tag} ${best.frameWidth}x${best.frameHeight} | ${Math.round(best.framesPerSecond || 0)}fps | ${mbps.toFixed(1)}Mbps`;
        }
      }, 1000);
    } else if (pc.iceConnectionState === "failed") {
      $("rtcHud").textContent = "🔴 接続失敗（再接続を押してください）";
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
    wantBgm: !isCall && webBgmOn,
    wantVoice,
    sessionMode: mode,
    viewerName: detectViewerLabel(),
    viewOnly: webViewOnly
  }, true);

  let applied = false;
  webRtcUnsubs.push(onSnapshot(sessionRef, async (snap) => {
    if (!snap.exists()) return;
    const data = snap.data();
    if (data.status === "ended_by_host") {
      showToast("⛔ 相手側で接続が終了されました");
      stopWebRtcViewer(); stopWebLocalTracks();
      webActiveSessionId = "";
      return;
    }
    if (data.status === "screen_share_off") {
      $("rtcHud").textContent = "⚪ 相手の画面共有がOFFです";
      return;
    }
    if (data.status === "error") {
      $("rtcHud").textContent = "🔴 相手エラー: " + (data.error || "不明");
      return;
    }
    if (!applied && data.answer?.sdp) {
      applied = true;
      await pc.setRemoteDescription(new RTCSessionDescription(data.answer));
    }
  }));

  webRtcUnsubs.push(onSnapshot(collection(sessionRef, "hostCandidates"), (snap) => {
    snap.docChanges().forEach((chg) => {
      if (chg.type === "added") {
        const c = chg.doc.data();
        pc.addIceCandidate(new RTCIceCandidate({ sdpMid: c.sdpMid, sdpMLineIndex: c.sdpMLineIndex, candidate: c.candidate })).catch(() => {});
      }
    });
  }));
}

$("webVoiceCallBtn").onclick = async () => {
  unlockIosAudioInGesture();
  webHostNeedsVoice = false; webHostNeedsCam = false;
  webCamOn = false;
  if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
  try {
    await acquireWebMicInGesture();
    webMicOn = true;
  } catch (e) {
    return showToast("マイク許可が必要です: " + e.message);
  }
  startWebRtcViewerV15("voice_call");
};

$("webVideoCallBtn").onclick = async () => {
  unlockIosAudioInGesture();
  webHostNeedsVoice = false; webHostNeedsCam = false;
  try {
    await acquireWebMicInGesture();
    webMicOn = true;
  } catch (e) {
    return showToast("マイク許可が必要です: " + e.message);
  }
  try {
    await acquireWebCamInGesture();
    webCamOn = true;
  } catch (e) {
    webCamOn = false;
    showToast("カメラ許可なし（受信のみで開始します）");
  }
  startWebRtcViewerV15("video_call");
};

$("webRtcStartBtn").onclick = async () => {
  unlockIosAudioInGesture();
  webHostNeedsVoice = false; webHostNeedsCam = false;
  try {
    if (webMicOn) await acquireWebMicInGesture();
    if (webCamOn) await acquireWebCamInGesture();
  } catch (e) {
    showToast("マイク/カメラ許可が必要です: " + e.message);
  }
  startWebRtcViewerV15("screen");
};

$("webRtcStopBtn").onclick = () => {
  notifyWebLeave();
  stopWebRtcViewer();
  stopWebLocalTracks();
  webMicOn = false; webCamOn = false;
  refreshWebCallUi();
};

$("rtcViewOnly").onchange = (e) => { webViewOnly = (e.target.value === "view"); refreshWebCallUi(); };
$("webBgmToggle").onclick = () => {
  unlockIosAudioInGesture();
  webBgmOn = !webBgmOn;
  sendWebRtcControl({ type: "bgm_pref", enabled: webBgmOn }, null, {});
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
  refreshWebCallUi();
  if (webRtcPc) startWebRtcViewerV15(webSessionMode);
};
$("webCamToggle").onclick = async () => {
  unlockIosAudioInGesture();
  if (!webCamOn) {
    try { await acquireWebCamInGesture(); webCamOn = true; }
    catch (e) { return showToast("カメラ許可エラー: " + e.message); }
    if (webSessionMode === "voice_call") webSessionMode = "video_call";
  } else {
    webCamOn = false;
    if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
    if (webCamSender) try { await webCamSender.replaceTrack(null); } catch {}
    sendWebRtcControl({ type: "viewer_cam", enabled: false }, null, {});
  }
  refreshWebCallUi();
  if (webRtcPc && webCamOn) startWebRtcViewerV15(webSessionMode);
};
$("webCamFlipBtn").onclick = async () => {
  webCamFacing = (webCamFacing === "user") ? "environment" : "user";
  if (webCamTrack) { try { webCamTrack.stop(); } catch {} webCamTrack = null; }
  try {
    const newTrack = await acquireWebCamInGesture();
    if (webCamSender && newTrack) await webCamSender.replaceTrack(newTrack);
    const myCam = $("myCamVideo");
    if (myCam && newTrack) myCam.srcObject = new MediaStream([newTrack]);
    refreshWebCallUi();
  } catch (e) { showToast("カメラ切替失敗: " + e.message); }
};

window.addEventListener("beforeunload", notifyWebLeave);

const _origSendCtrl = sendWebRtcControl;
sendWebRtcControl = (dcObj, fsType, fsPayload) => {
  const isCall = (webSessionMode === "voice_call" || webSessionMode === "video_call");
  if ((isCall || webViewOnly || !webHostAllowsRemote) && ["tap", "swipe", "nav", "text"].includes(dcObj?.type)) return;
  _origSendCtrl(dcObj, fsType, fsPayload);
};
refreshWebCallUi();
