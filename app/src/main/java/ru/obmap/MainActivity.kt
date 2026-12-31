package ru.obmap

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import android.webkit.*
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URL
import kotlin.concurrent.thread

private const val HOST = "app.local"
private const val IMPORT = 1
private const val PICK = 2
private const val LOCATION = 3

class MainActivity : Activity() {
    private lateinit var web: WebView
    private var maps = listOf<SQLiteDatabase>()
    private var names = listOf<String>()
    private var fileResult: ValueCallback<Array<Uri>>? = null
    private var geo: Pair<String, GeolocationPermissions.Callback>? = null
    private val dir by lazy { File(filesDir, "maps").apply { mkdirs() } }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        openMaps()
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.setGeolocationEnabled(true)
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest) = serve(r.url)
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                if (r.url.path != "/import") return false
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                startActivityForResult(i, IMPORT)
                return true
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, cb: GeolocationPermissions.Callback) {
                if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    cb.invoke(origin, true, false)
                } else {
                    geo = origin to cb
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION), LOCATION)
                }
            }
            override fun onShowFileChooser(v: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
                fileResult?.onReceiveValue(null)
                fileResult = cb
                startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("*/*"), PICK)
                return true
            }
        }
        setContentView(web)
        web.loadUrl("https://$HOST/")
    }

    private fun openMaps() {
        maps.forEach { it.close() }
        val files = dir.listFiles { f -> f.name.endsWith(".mbtiles") }.orEmpty().sortedBy { it.name }
        val opened = files.mapNotNull { f ->
            runCatching { f.nameWithoutExtension to
                SQLiteDatabase.openDatabase(f.path, null, SQLiteDatabase.OPEN_READONLY) }.getOrNull()
        }
        names = opened.map { it.first }
        maps = opened.map { it.second }
    }

    private fun response(type: String, data: ByteArray) =
        WebResourceResponse(type, "utf-8", data.inputStream())

    private fun missing() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
        emptyMap(), ByteArray(0).inputStream())

    private fun serve(url: Uri): WebResourceResponse? {
        // Библиотеку карты скачиваем один раз, дальше она работает без сети
        if (url.host == "cdnjs.cloudflare.com") return runCatching {
            val file = File(filesDir, url.lastPathSegment!!)
            if (!file.exists()) {
                val bytes = URL(url.toString()).readBytes()
                file.writeBytes(bytes)
            }
            val type = if (file.name.endsWith(".css")) "text/css" else "application/javascript"
            response(type, file.readBytes())
        }.getOrNull()
        if (url.host != HOST) return null
        return runCatching {
            val p = url.pathSegments
            when {
                p.isEmpty() -> response("text/html", assets.open("index.html").readBytes())
                p[0] == "layers.json" -> response("application/json", layers().toByteArray())
                p[0] == "tiles" -> {
                    val (i, z, x, y) = p.drop(1).map { it.toInt() }
                    val row = (1 shl z) - 1 - y
                    maps[i].rawQuery("SELECT tile_data FROM tiles WHERE zoom_level=$z " +
                        "AND tile_column=$x AND tile_row=$row", null).use {
                        if (it.moveToFirst()) response("image/png", it.getBlob(0)) else missing()
                    }
                }
                else -> missing()
            }
        }.getOrElse { missing() }
    }

    private fun layers(): String {
        val list = JSONArray()
        maps.forEachIndexed { i, db ->
            val meta = mutableMapOf<String, String>()
            db.rawQuery("SELECT name, value FROM metadata", null).use {
                while (it.moveToNext()) meta[it.getString(0)] = it.getString(1)
            }
            val item = JSONObject().put("id", i).put("name", names[i])
                .put("format", meta["format"] ?: "png")
            db.rawQuery("SELECT min(zoom_level), max(zoom_level) FROM tiles", null).use {
                it.moveToFirst()
                item.put("min", it.getInt(0)).put("max", it.getInt(1))
            }
            meta["bounds"]?.split(",")?.map { it.trim().toDouble() }?.let { (w, s, e, n) ->
                item.put("bounds", JSONArray().put(JSONArray().put(s).put(w)).put(JSONArray().put(n).put(e)))
            }
            list.put(item)
        }
        return list.toString()
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request == PICK) {
            fileResult?.onReceiveValue(data?.data?.let { arrayOf(it) })
            fileResult = null
            return
        }
        if (request != IMPORT || result != RESULT_OK || data == null) return
        val uris = data.clipData?.let { c -> (0 until c.itemCount).map { c.getItemAt(it).uri } }
            ?: listOfNotNull(data.data)
        toast("Копирую карты, подождите. Не закрывайте приложение.")
        thread {
            val errors = uris.count { runCatching { copy(it) }.isFailure }
            runOnUiThread {
                openMaps()
                web.reload()
                toast(if (errors == 0) "Карты добавлены" else "Не удалось добавить файлов: $errors")
            }
        }
    }

    private fun copy(uri: Uri) {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)!!
            .use { it.moveToFirst(); File(it.getString(0)).name }
        require(name.endsWith(".mbtiles", ignoreCase = true))
        val part = File(dir, "$name.part")
        contentResolver.openInputStream(uri)!!.use { input -> part.outputStream().use { input.copyTo(it) } }
        check(part.renameTo(File(dir, name.dropLast(8) + ".mbtiles")))
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, results: IntArray) {
        if (code != LOCATION) return
        geo?.let { (origin, cb) -> cb.invoke(origin, results.any { it == PackageManager.PERMISSION_GRANTED }, false) }
        geo = null
    }
}
