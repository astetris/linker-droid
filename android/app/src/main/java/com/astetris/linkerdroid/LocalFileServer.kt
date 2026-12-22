package com.astetris.linkerdroid

import android.content.Context
import android.os.Environment
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalFileServer(private val context: Context, private val port: Int, private val authToken: String) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false
    private val rootDir: File = Environment.getExternalStorageDirectory()

    fun start() {
        if (running) return
        running = true
        pool.execute {
            try {
                serverSocket = ServerSocket(port)
                while (running) {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { handleClient(client) }
                }
            } catch (_: Exception) { running = false }
        }
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 30000
                val input = BufferedInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                val reqLine = readAsciiLine(input) ?: return
                val parts = reqLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]; val fullPath = parts[1]

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                if (method == "OPTIONS") { sendBytes(out, "204 No Content", "text/plain", ByteArray(0)); return }

                val pathOnly = fullPath.substringBefore("?")
                val q = parseQuery(fullPath.substringAfter("?", ""))
                val provided = q["token"] ?: headers["x-linker-token"] ?: parseCookieToken(headers["cookie"])
                if (provided != authToken) {
                    sendBytes(out, "401 Unauthorized", "text/plain; charset=utf-8", "トークン無効".toByteArray()); return
                }
                val extra = if (q["token"] == authToken) "Set-Cookie: ld_token=$authToken; Path=/; SameSite=Lax\r\n" else ""

                when (pathOnly) {
                    "/" -> sendBytes(out, "200 OK", "text/html; charset=utf-8", buildHtmlPage().toByteArray(), extra)
                    "/api/list" -> handleList(out, q["path"] ?: "")
                    "/api/download" -> handleFileStream(out, q["path"] ?: "", true)
                    "/api/preview" -> handleFileStream(out, q["path"] ?: "", false)
                    "/api/upload" -> handleUpload(input, out, headers, q["path"] ?: "", q["name"] ?: "upload.bin")
                    "/api/mkdir" -> handleMkdir(out, q["path"] ?: "", q["name"] ?: "")
                    "/api/delete" -> handleDelete(out, q["path"] ?: "")
                    "/api/zip" -> handleZip(input, out, headers)
                    "/api/camera/snap" -> handleCameraSnap(out, q["facing"] == "front", q["flash"] == "1")
                    "/api/apk" -> handleApkExtract(out, q["pkg"] ?: "")
                    "/api/screen/frame" -> handleScreenFrame(out)
                    "/api/screen/mjpeg" -> handleScreenMjpeg(sock, out)
                    "/api/control" -> handleLanControl(input, out, headers)
                    else -> sendBytes(out, "404 Not Found", "text/plain", "Not Found".toByteArray())
                }
            } catch (_: Exception) {}
        }
    }


    private fun handleScreenMjpeg(sock: Socket, out: OutputStream) {
        if (!ScreenCaptureManager.isCapturing) {
            sendBytes(out, "404 Not Found", "text/plain", "Not active".toByteArray()); return
        }
        try {
            sock.soTimeout = 0
            val boundary = "linkerdroidframe"
            val hdr = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
                "Cache-Control: no-store, no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            out.write(hdr.toByteArray())
            out.flush()
            var lastSeq = -1L
            var lastSentAt = 0L
            while (running && ScreenCaptureManager.isCapturing) {
                val seq = ScreenCaptureManager.frameSeq
                val jpg = ScreenCaptureManager.latestLanJpeg
                val now = System.currentTimeMillis()
                if (jpg != null && (seq != lastSeq || now - lastSentAt > 2500L)) {
                    lastSeq = seq
                    lastSentAt = now
                    val part = "--$boundary\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpg.size}\r\n\r\n"
                    out.write(part.toByteArray())
                    out.write(jpg)
                    out.write("\r\n".toByteArray())
                    out.flush()
                } else {
                    Thread.sleep(20)
                }
            }
        } catch (_: Exception) {}
    }

    private fun handleScreenFrame(out: OutputStream) {
        val jpg = ScreenCaptureManager.latestLanJpeg
        if (!ScreenCaptureManager.isCapturing || jpg == null) {
            sendBytes(out, "404 Not Found", "text/plain", "Not active".toByteArray()); return
        }
        sendBytes(out, "200 OK", "image/jpeg", jpg, "Cache-Control: no-store\r\n")
    }

    private fun handleLanControl(input: InputStream, out: OutputStream, headers: Map<String, String>) {
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(len); var off = 0
        while (off < len) { val r = input.read(body, off, len - off); if (r <= 0) break; off += r }
        val svc = LinkerAccessibilityService.instance
        if (svc == null) { sendBytes(out, "403 Forbidden", "application/json", """{"ok":false}""".toByteArray()); return }
        try {
            val j = JSONObject(String(body, Charsets.UTF_8))
            when (j.optString("type")) {
                "tap" -> svc.performTap(j.optDouble("x", 0.5).toFloat(), j.optDouble("y", 0.5).toFloat())
                "swipe" -> svc.performSwipe(j.optDouble("x1", 0.5).toFloat(), j.optDouble("y1", 0.5).toFloat(), j.optDouble("x2", 0.5).toFloat(), j.optDouble("y2", 0.5).toFloat(), j.optLong("duration", 260L))
                "nav" -> svc.performNav(j.optString("action"))
                "text" -> svc.inputText(j.optString("text"))
            }
            sendBytes(out, "200 OK", "application/json", """{"ok":true}""".toByteArray())
        } catch (_: Exception) { sendBytes(out, "400 Bad Request", "application/json", """{"ok":false}""".toByteArray()) }
    }

    private fun handleCameraSnap(out: OutputStream, useFront: Boolean, flashOn: Boolean) {
        val jpg = RemoteCameraHelper.captureJpeg(context, useFront, flashOn, 720)
        if (jpg == null) { sendBytes(out, "500 Internal Server Error", "text/plain", "Camera error".toByteArray()); return }
        sendBytes(out, "200 OK", "image/jpeg", jpg, "Cache-Control: no-store\r\n")
    }

    private fun handleApkExtract(out: OutputStream, pkg: String) {
        try {
            val apkFile = File(context.packageManager.getApplicationInfo(pkg, 0).sourceDir)
            if (!apkFile.exists()) { sendBytes(out, "404 Not Found", "text/plain", "Not found".toByteArray()); return }
            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\nContent-Length: ${apkFile.length()}\r\nContent-Disposition: attachment; filename=\"${pkg}.apk\"\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n".toByteArray())
            FileInputStream(apkFile).use { fis -> val buf = ByteArray(65536); while (true) { val r = fis.read(buf); if (r <= 0) break; out.write(buf, 0, r) } }
            out.flush()
        } catch (_: Exception) { sendBytes(out, "404 Not Found", "text/plain", "Failed".toByteArray()) }
    }

    private fun safeResolve(rel: String): File? {
        val clean = rel.trimStart('/')
        val target = if (clean.isEmpty()) rootDir else File(rootDir, clean)
        val canonRoot = rootDir.canonicalPath; val canonTarget = target.canonicalPath
        return if (canonTarget == canonRoot || canonTarget.startsWith("$canonRoot/")) target else null
    }

    private fun handleList(out: OutputStream, relPath: String) {
        val dir = safeResolve(relPath)
        if (dir == null || !dir.exists() || !dir.isDirectory) { sendBytes(out, "400 Bad Request", "application/json", """{"error":"全ファイルアクセス権限を許可してください"}""".toByteArray()); return }
        val arr = JSONArray()
        for (f in dir.listFiles()?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }) ?: emptyList()) {
            arr.put(JSONObject().put("name", f.name).put("path", f.canonicalPath.removePrefix(rootDir.canonicalPath).trimStart('/')).put("isDir", f.isDirectory).put("size", if (f.isDirectory) 0 else f.length()))
        }
        sendBytes(out, "200 OK", "application/json; charset=utf-8", JSONObject().put("path", relPath.trim('/')).put("items", arr).toString().toByteArray())
    }

    private fun handleFileStream(out: OutputStream, relPath: String, asAttachment: Boolean) {
        val f = safeResolve(relPath)
        if (f == null || !f.exists() || !f.isFile) { sendBytes(out, "404 Not Found", "text/plain", "Not found".toByteArray()); return }
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"
        val disp = if (asAttachment) "attachment; filename=\"${f.name.replace("\"", "_")}\"" else "inline"
        out.write("HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${f.length()}\r\nContent-Disposition: $disp\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n".toByteArray())
        FileInputStream(f).use { fis -> val buf = ByteArray(65536); while (true) { val r = fis.read(buf); if (r <= 0) break; out.write(buf, 0, r) } }
        out.flush()
    }

    private fun handleUpload(input: InputStream, out: OutputStream, headers: Map<String, String>, relDir: String, rawName: String) {
        val dir = safeResolve(relDir); val name = File(rawName).name
        if (dir == null || !dir.isDirectory || name.isBlank()) { sendBytes(out, "400 Bad Request", "text/plain", "Invalid".toByteArray()); return }
        var rem = headers["content-length"]?.toLongOrNull() ?: 0L
        FileOutputStream(File(dir, name)).use { fos ->
            val buf = ByteArray(65536)
            while (rem > 0) { val r = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt()); if (r <= 0) break; fos.write(buf, 0, r); rem -= r }
        }
        sendBytes(out, "200 OK", "application/json", """{"ok":true}""".toByteArray())
    }

    private fun handleMkdir(out: OutputStream, relDir: String, rawName: String) {
        val dir = safeResolve(relDir); val name = File(rawName).name
        if (dir == null || name.isBlank()) { sendBytes(out, "400 Bad Request", "text/plain", "Invalid".toByteArray()); return }
        File(dir, name).mkdirs()
        sendBytes(out, "200 OK", "application/json", """{"ok":true}""".toByteArray())
    }

    private fun handleDelete(out: OutputStream, relPath: String) {
        val f = safeResolve(relPath)
        if (f == null || f.canonicalPath == rootDir.canonicalPath) { sendBytes(out, "400 Bad Request", "text/plain", "Invalid".toByteArray()); return }
        f.deleteRecursively()
        sendBytes(out, "200 OK", "application/json", """{"ok":true}""".toByteArray())
    }

    private fun handleZip(input: InputStream, out: OutputStream, headers: Map<String, String>) {
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(len); var off = 0
        while (off < len) { val r = input.read(body, off, len - off); if (r <= 0) break; off += r }
        val paths = String(body, Charsets.UTF_8).lines().map { it.trim() }.filter { it.isNotEmpty() }
        out.write("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Disposition: attachment; filename=\"linkerdroid-files.zip\"\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n".toByteArray())
        ZipOutputStream(out).use { zos ->
            val buf = ByteArray(32768)
            for (p in paths) {
                val f = safeResolve(p) ?: continue
                if (f.exists() && f.isFile) {
                    zos.putNextEntry(ZipEntry(f.name))
                    FileInputStream(f).use { fis -> while (true) { val r = fis.read(buf); if (r <= 0) break; zos.write(buf, 0, r) } }
                    zos.closeEntry()
                }
            }
        }
        out.flush()
    }

    private fun sendBytes(out: OutputStream, status: String, mime: String, data: ByteArray, extra: String = "") {
        out.write("HTTP/1.1 $status\r\nContent-Type: $mime\r\nContent-Length: ${data.size}\r\nAccess-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\n${extra}Connection: close\r\n\r\n".toByteArray())
        out.write(data); out.flush()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("UTF-8")
    }

    private fun parseQuery(q: String): Map<String, String> =
        if (q.isEmpty()) emptyMap() else q.split("&").mapNotNull {
            val i = it.indexOf('=')
            if (i > 0) URLDecoder.decode(it.substring(0, i), "UTF-8") to URLDecoder.decode(it.substring(i + 1), "UTF-8") else null
        }.toMap()

    private fun parseCookieToken(h: String?): String? =
        h?.split(";")?.map { it.trim() }?.firstOrNull { it.startsWith("ld_token=") }?.removePrefix("ld_token=")

    private fun buildHtmlPage(): String = """
<!DOCTYPE html><html lang="ja"><head><meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>LinkerDroid LANファイル転送</title>
<style>
  body{margin:0;background:#0b1120;color:#e2e8f0;font-family:system-ui,sans-serif;padding:16px;max-width:960px;margin:auto}
  .top{display:flex;flex-wrap:wrap;gap:8px;align-items:center;justify-content:space-between;margin-bottom:14px}
  button{background:#1e293b;color:#e2e8f0;border:1px solid #334155;padding:9px 14px;border-radius:10px;cursor:pointer;font-weight:700}
  button.primary{background:linear-gradient(135deg,#38bdf8,#818cf8);color:#06101f;border:none}
  .card{background:#111a2e;border:1px solid #233252;border-radius:14px;padding:14px;margin-bottom:12px}
  .item{display:flex;align-items:center;justify-content:space-between;gap:8px;padding:10px;border-bottom:1px solid #1e293b}
  .name{cursor:pointer;flex:1;word-break:break-all}.muted{color:#94a3b8;font-size:12px}
  #previewBox{margin-top:12px;text-align:center}#previewBox img,#previewBox video{max-width:100%;max-height:420px;border-radius:10px}
</style></head><body>
<div class="top">
  <div><strong style="font-size:18px;color:#38bdf8">🚀 LinkerDroid LANファイルマネージャー</strong><div id="curPath" class="muted">/</div></div>
  <div style="display:flex;gap:8px;flex-wrap:wrap">
    <button onclick="goUp()">⬆ 上へ</button><button onclick="makeDir()">📁 新規フォルダ</button>
    <button class="primary" onclick="zipSelected()">📦 選択をZIPで一括DL</button>
  </div>
</div>
<div class="card"><input id="upFiles" type="file" multiple /><button class="primary" onclick="uploadFiles()">📤 一括アップロード</button><span id="upStatus" class="muted" style="margin-left:8px"></span></div>
<div id="previewBox"></div><div id="listBox" class="card">読み込み中...</div>
<script>
let cur="";
async function load(p){cur=p||"";document.getElementById("curPath").textContent="/"+cur;document.getElementById("previewBox").innerHTML="";
  const d=await(await fetch("/api/list?path="+encodeURIComponent(cur))).json();
  const box=document.getElementById("listBox");if(d.error){box.textContent=d.error;return;}box.innerHTML="";
  for(const it of d.items){const r=document.createElement("div");r.className="item";
    const sz=it.isDir?"フォルダ":(it.size>1048576?(it.size/1048576).toFixed(1)+" MB":(it.size/1024).toFixed(1)+" KB");
    r.innerHTML=(it.isDir?"":"<input type='checkbox' class='sel' value='"+encodeURIComponent(it.path)+"' />")
      +"<div class='name'>"+(it.isDir?"📁 ":"📄 ")+it.name+"<div class='muted'>"+sz+"</div></div>"
      +"<div style='display:flex;gap:6px'>"+(it.isDir?"":"<button onclick='pv(\""+encodeURIComponent(it.path)+"\",\""+it.name.replace(/"/g,"")+"\")'>👁</button><a href='/api/download?path="+encodeURIComponent(it.path)+"'><button>⬇</button></a>")
      +"<button onclick='del(\""+encodeURIComponent(it.path)+"\")' style='color:#f43f5e'>🗑</button></div>";
    if(it.isDir)r.querySelector(".name").onclick=()=>load(it.path);box.appendChild(r);}}
function goUp(){if(!cur)return;const i=cur.lastIndexOf("/");load(i>0?cur.slice(0,i):"");}
async function uploadFiles(){const fs=document.getElementById("upFiles").files;const st=document.getElementById("upStatus");
  for(let i=0;i<fs.length;i++){st.textContent="送信中("+(i+1)+"/"+fs.length+")";await fetch("/api/upload?path="+encodeURIComponent(cur)+"&name="+encodeURIComponent(fs[i].name),{method:"POST",body:fs[i]});}
  st.textContent="✅ 完了";document.getElementById("upFiles").value="";load(cur);}
async function makeDir(){const n=prompt("フォルダ名");if(n){await fetch("/api/mkdir?path="+encodeURIComponent(cur)+"&name="+encodeURIComponent(n),{method:"POST"});load(cur);}}
async function del(p){if(confirm("削除しますか？")){await fetch("/api/delete?path="+p,{method:"POST"});load(cur);}}
function pv(p,n){const b=document.getElementById("previewBox"),u="/api/preview?path="+p,l=n.toLowerCase();
  if(/\.(png|jpe?g|gif|webp)$/.test(l))b.innerHTML="<img src='"+u+"'/>";
  else if(/\.(mp4|webm|mov)$/.test(l))b.innerHTML="<video controls src='"+u+"'></video>";
  else if(/\.(mp3|wav|m4a|ogg)$/.test(l))b.innerHTML="<audio controls src='"+u+"'></audio>";else window.open(u,"_blank");}
async function zipSelected(){const cs=Array.from(document.querySelectorAll(".sel:checked")).map(c=>decodeURIComponent(c.value));
  if(!cs.length)return alert("ファイルを選択してください");
  const blob=await(await fetch("/api/zip",{method:"POST",body:cs.join("\n")})).blob();
  const a=document.createElement("a");a.href=URL.createObjectURL(blob);a.download="linkerdroid-files.zip";a.click();}
load("");
</script></body></html>
""".trimIndent()
}
