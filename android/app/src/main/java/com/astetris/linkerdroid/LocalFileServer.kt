package com.astetris.linkerdroid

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

class LocalFileServer(
    private val port: Int,
    private val authToken: String
) {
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
            } catch (_: Exception) {
                running = false
            }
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

                val requestLine = readAsciiLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val fullPath = parts[1]

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                }

                if (method == "OPTIONS") {
                    sendBytes(out, "204 No Content", "text/plain", ByteArray(0))
                    return
                }

                val pathOnly = fullPath.substringBefore("?")
                val queryMap = parseQuery(fullPath.substringAfter("?", ""))

                val cookieToken = parseCookieToken(headers["cookie"])
                val providedToken = queryMap["token"] ?: headers["x-linker-token"] ?: cookieToken
                if (providedToken != authToken) {
                    sendBytes(
                        out,
                        "401 Unauthorized",
                        "text/plain; charset=utf-8",
                        "認証トークンが無効です。LinkerDroid Webまたはアプリ画面のURLからアクセスしてください。".toByteArray()
                    )
                    return
                }

                val extraHeader = if (queryMap["token"] == authToken) {
                    "Set-Cookie: ld_token=$authToken; Path=/; SameSite=Lax\r\n"
                } else ""

                when (pathOnly) {
                    "/" -> sendBytes(out, "200 OK", "text/html; charset=utf-8", buildHtmlPage().toByteArray(), extraHeader)
                    "/api/list" -> handleList(out, queryMap["path"] ?: "")
                    "/api/download" -> handleFileStream(out, queryMap["path"] ?: "", true)
                    "/api/preview" -> handleFileStream(out, queryMap["path"] ?: "", false)
                    "/api/upload" -> handleUpload(input, out, headers, queryMap["path"] ?: "", queryMap["name"] ?: "upload.bin")
                    "/api/mkdir" -> handleMkdir(out, queryMap["path"] ?: "", queryMap["name"] ?: "")
                    "/api/delete" -> handleDelete(out, queryMap["path"] ?: "")
                    "/api/zip" -> handleZip(input, out, headers)
                    else -> sendBytes(out, "404 Not Found", "text/plain", "Not Found".toByteArray())
                }
            } catch (_: Exception) {}
        }
    }

    private fun safeResolve(rel: String): File? {
        val clean = rel.trimStart('/')
        val target = if (clean.isEmpty()) rootDir else File(rootDir, clean)
        val canonRoot = rootDir.canonicalPath
        val canonTarget = target.canonicalPath
        return if (canonTarget == canonRoot || canonTarget.startsWith("$canonRoot/")) target else null
    }

    private fun handleList(out: OutputStream, relPath: String) {
        val dir = safeResolve(relPath)
        if (dir == null || !dir.exists() || !dir.isDirectory) {
            sendBytes(out, "400 Bad Request", "application/json", """{"error":"ディレクトリを開けません。スマホ側で全ファイルアクセス権限を許可してください。"}""".toByteArray())
            return
        }
        val arr = JSONArray()
        val children = dir.listFiles()?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }) ?: emptyList()
        for (f in children) {
            val obj = JSONObject()
            val rel = f.canonicalPath.removePrefix(rootDir.canonicalPath).trimStart('/')
            obj.put("name", f.name)
            obj.put("path", rel)
            obj.put("isDir", f.isDirectory)
            obj.put("size", if (f.isDirectory) 0 else f.length())
            obj.put("modified", f.lastModified())
            arr.put(obj)
        }
        val res = JSONObject()
        res.put("path", relPath.trim('/'))
        res.put("items", arr)
        sendBytes(out, "200 OK", "application/json; charset=utf-8", res.toString().toByteArray())
    }

    private fun handleFileStream(out: OutputStream, relPath: String, asAttachment: Boolean) {
        val f = safeResolve(relPath)
        if (f == null || !f.exists() || !f.isFile) {
            sendBytes(out, "404 Not Found", "text/plain", "File not found".toByteArray())
            return
        }
        val ext = f.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val disp = if (asAttachment) "attachment; filename=\"${f.name.replace("\"", "_")}\"" else "inline"
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: ${f.length()}\r\n" +
            "Content-Disposition: $disp\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray())
        FileInputStream(f).use { fis ->
            val buf = ByteArray(65536)
            while (true) {
                val r = fis.read(buf)
                if (r <= 0) break
                out.write(buf, 0, r)
            }
        }
        out.flush()
    }

    private fun handleUpload(input: InputStream, out: OutputStream, headers: Map<String, String>, relDir: String, rawName: String) {
        val dir = safeResolve(relDir)
        val safeName = File(rawName).name
        if (dir == null || !dir.isDirectory || safeName.isBlank()) {
            sendBytes(out, "400 Bad Request", "text/plain", "Invalid path".toByteArray())
            return
        }
        val len = headers["content-length"]?.toLongOrNull() ?: 0L
        val target = File(dir, safeName)
        FileOutputStream(target).use { fos ->
            val buf = ByteArray(65536)
            var remaining = len
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val r = input.read(buf, 0, toRead)
                if (r <= 0) break
                fos.write(buf, 0, r)
                remaining -= r
            }
        }
        sendBytes(out, "200 OK", "application/json", """{"ok":true}""".toByteArray())
    }

    private fun handleMkdir(out: OutputStream, relDir: String, rawName: String) {
        val dir = safeResolve(relDir)
        val safeName = File(rawName).name
        if (dir == null || safeName.isBlank()) {
            sendBytes(out, "400 Bad Request", "text/plain", "Invalid".toByteArray())
            return
        }
        File(dir, safeName).mkdirs()
        sendBytes(out, "200 OK", "application/json", """{"ok":true}""".toByteArray())
    }

    private fun handleDelete(out: OutputStream, relPath: String) {
        val f = safeResolve(relPath)
        if (f == null || f.canonicalPath == rootDir.canonicalPath) {
            sendBytes(out, "400 Bad Request", "text/plain", "Cannot delete".toByteArray())
            return
        }
        f.deleteRecursively()
        sendBytes(out, "200 OK", "application/json", """{"ok":true}""".toByteArray())
    }

    private fun handleZip(input: InputStream, out: OutputStream, headers: Map<String, String>) {
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val bodyBytes = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val r = input.read(bodyBytes, offset, len - offset)
            if (r <= 0) break
            offset += r
        }
        val paths = String(bodyBytes, Charsets.UTF_8).lines().map { it.trim() }.filter { it.isNotEmpty() }
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/zip\r\n" +
            "Content-Disposition: attachment; filename=\"linkerdroid-files.zip\"\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray())
        ZipOutputStream(out).use { zos ->
            val buf = ByteArray(32768)
            for (p in paths) {
                val f = safeResolve(p) ?: continue
                if (f.exists() && f.isFile) {
                    zos.putNextEntry(ZipEntry(f.name))
                    FileInputStream(f).use { fis ->
                        while (true) {
                            val r = fis.read(buf)
                            if (r <= 0) break
                            zos.write(buf, 0, r)
                        }
                    }
                    zos.closeEntry()
                }
            }
        }
        out.flush()
    }

    private fun sendBytes(out: OutputStream, status: String, mime: String, data: ByteArray, extraHeaders: String = "") {
        val header = "HTTP/1.1 $status\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: ${data.size}\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Headers: *\r\n" +
            extraHeaders +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray())
        out.write(data)
        out.flush()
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

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val map = mutableMapOf<String, String>()
        for (pair in q.split("&")) {
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }

    private fun parseCookieToken(cookieHeader: String?): String? {
        if (cookieHeader.isNullOrBlank()) return null
        return cookieHeader.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("ld_token=") }
            ?.removePrefix("ld_token=")
    }

    private fun buildHtmlPage(): String = """
<!DOCTYPE html>
<html lang="ja">
<head>
<meta charset="UTF-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>LinkerDroid LANファイル転送</title>
<style>
  body{margin:0;background:#0b1120;color:#e2e8f0;font-family:system-ui,sans-serif;padding:16px;max-width:960px;margin:auto}
  .top{display:flex;flex-wrap:wrap;gap:8px;align-items:center;justify-content:space-between;margin-bottom:14px}
  button{background:#1e293b;color:#e2e8f0;border:1px solid #334155;padding:9px 14px;border-radius:10px;cursor:pointer;font-weight:700}
  button.primary{background:linear-gradient(135deg,#38bdf8,#818cf8);color:#06101f;border:none}
  .card{background:#111a2e;border:1px solid #233252;border-radius:14px;padding:14px;margin-bottom:12px}
  .item{display:flex;align-items:center;justify-content:space-between;gap:8px;padding:10px;border-bottom:1px solid #1e293b}
  .item:last-child{border-bottom:none}
  .name{cursor:pointer;flex:1;word-break:break-all}
  .muted{color:#94a3b8;font-size:12px}
  #previewBox{margin-top:12px;text-align:center}
  #previewBox img,#previewBox video{max-width:100%;max-height:420px;border-radius:10px}
</style>
</head>
<body>
<div class="top">
  <div><strong style="font-size:18px;color:#38bdf8">🚀 LinkerDroid LANファイルマネージャー</strong><div id="curPath" class="muted">/</div></div>
  <div style="display:flex;gap:8px;flex-wrap:wrap">
    <button onclick="goUp()">⬆ 上へ</button>
    <button onclick="makeDir()">📁 新規フォルダ</button>
    <button class="primary" onclick="zipSelected()">📦 選択をZIPで一括DL</button>
  </div>
</div>
<div class="card">
  <input id="upFiles" type="file" multiple />
  <button class="primary" onclick="uploadFiles()">📤 複数ファイル一括アップロード</button>
  <span id="upStatus" class="muted" style="margin-left:8px"></span>
</div>
<div id="previewBox"></div>
<div id="listBox" class="card">読み込み中...</div>
<script>
let cur = "";
async function load(p) {
  cur = p || "";
  document.getElementById("curPath").textContent = "/" + cur;
  document.getElementById("previewBox").innerHTML = "";
  const res = await fetch("/api/list?path=" + encodeURIComponent(cur));
  const data = await res.json();
  if (data.error) { document.getElementById("listBox").textContent = data.error; return; }
  const box = document.getElementById("listBox");
  box.innerHTML = "";
  if (!data.items.length) { box.innerHTML = "<div class='muted'>空のフォルダです</div>"; return; }
  for (const it of data.items) {
    const row = document.createElement("div");
    row.className = "item";
    const sizeText = it.isDir ? "フォルダ" : (it.size > 1048576 ? (it.size/1048576).toFixed(1)+" MB" : (it.size/1024).toFixed(1)+" KB");
    row.innerHTML = (it.isDir ? "" : "<input type='checkbox' class='sel' value='"+encodeURIComponent(it.path)+"' />")
      + "<div class='name'>"+(it.isDir?"📁 ":"📄 ")+it.name+"<div class='muted'>"+sizeText+"</div></div>"
      + "<div style='display:flex;gap:6px'>"
      + (it.isDir ? "" : "<button onclick='previewFile(\""+encodeURIComponent(it.path)+"\",\""+it.name.replace(/"/g,"")+"\")'>👁</button>")
      + (it.isDir ? "" : "<a href='/api/download?path="+encodeURIComponent(it.path)+"'><button>⬇</button></a>")
      + "<button onclick='delItem(\""+encodeURIComponent(it.path)+"\")' style='color:#f43f5e'>🗑</button></div>";
    if (it.isDir) row.querySelector(".name").onclick = () => load(it.path);
    box.appendChild(row);
  }
}
function goUp() {
  if (!cur) return;
  const idx = cur.lastIndexOf("/");
  load(idx > 0 ? cur.slice(0, idx) : "");
}
async function uploadFiles() {
  const files = document.getElementById("upFiles").files;
  if (!files.length) return;
  const st = document.getElementById("upStatus");
  for (let i = 0; i < files.length; i++) {
    st.textContent = "送信中 (" + (i+1) + "/" + files.length + "): " + files[i].name;
    await fetch("/api/upload?path=" + encodeURIComponent(cur) + "&name=" + encodeURIComponent(files[i].name), {
      method: "POST", body: files[i]
    });
  }
  st.textContent = "✅ 完了！";
  document.getElementById("upFiles").value = "";
  load(cur);
}
async function makeDir() {
  const name = prompt("作成するフォルダ名");
  if (!name) return;
  await fetch("/api/mkdir?path=" + encodeURIComponent(cur) + "&name=" + encodeURIComponent(name), { method: "POST" });
  load(cur);
}
async function delItem(encPath) {
  if (!confirm("削除しますか？")) return;
  await fetch("/api/delete?path=" + encPath, { method: "POST" });
  load(cur);
}
function previewFile(encPath, name) {
  const box = document.getElementById("previewBox");
  const url = "/api/preview?path=" + encPath;
  const lower = name.toLowerCase();
  if (/\.(png|jpe?g|gif|webp|bmp)$/.test(lower)) box.innerHTML = "<img src='"+url+"' />";
  else if (/\.(mp4|webm|mov)$/.test(lower)) box.innerHTML = "<video controls src='"+url+"'></video>";
  else if (/\.(mp3|wav|ogg|m4a)$/.test(lower)) box.innerHTML = "<audio controls src='"+url+"'></audio>";
  else window.open(url, "_blank");
}
async function zipSelected() {
  const checks = Array.from(document.querySelectorAll(".sel:checked")).map(c => decodeURIComponent(c.value));
  if (!checks.length) return alert("ZIPに含めるファイルにチェックを入れてください");
  const res = await fetch("/api/zip", { method: "POST", body: checks.join("\n") });
  const blob = await res.blob();
  const a = document.createElement("a");
  a.href = URL.createObjectURL(blob);
  a.download = "linkerdroid-files.zip";
  a.click();
}
load("");
</script>
</body>
</html>
""".trimIndent()
}
