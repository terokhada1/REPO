package com.example.ghuploader

import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private lateinit var prefs: SharedPreferences
    private lateinit var etOwner: EditText
    private lateinit var etRepo: EditText
    private lateinit var etBranch: EditText
    private lateinit var etSub: EditText
    private lateinit var etToken: EditText
    private lateinit var etMsg: EditText
    private lateinit var tvFolder: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnUpload: Button
    private var folderUri: Uri? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val key = MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        prefs = EncryptedSharedPreferences.create(
            this, "ghup_secure", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )

        etOwner = findViewById(R.id.etOwner)
        etRepo = findViewById(R.id.etRepo)
        etBranch = findViewById(R.id.etBranch)
        etSub = findViewById(R.id.etSub)
        etToken = findViewById(R.id.etToken)
        etMsg = findViewById(R.id.etMsg)
        tvFolder = findViewById(R.id.tvFolder)
        tvLog = findViewById(R.id.tvLog)
        btnUpload = findViewById(R.id.btnUpload)

        loadSettings()

        findViewById<Button>(R.id.btnSave).setOnClickListener {
            saveSettings(); Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.btnPick).setOnClickListener {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
            startActivityForResult(i, 1)
        }
        btnUpload.setOnClickListener { saveSettings(); startUpload() }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            folderUri = uri
            prefs.edit().putString("folder", uri.toString()).apply()
            showFolder()
        }
    }

    private fun loadSettings() {
        etOwner.setText(prefs.getString("owner", ""))
        etRepo.setText(prefs.getString("repo", ""))
        etBranch.setText(prefs.getString("branch", "main"))
        etSub.setText(prefs.getString("sub", ""))
        etToken.setText(prefs.getString("token", ""))
        etMsg.setText(prefs.getString("msg", "Upload from phone"))
        prefs.getString("folder", null)?.let { folderUri = Uri.parse(it) }
        showFolder()
    }

    private fun saveSettings() {
        prefs.edit()
            .putString("owner", etOwner.text.toString().trim())
            .putString("repo", etRepo.text.toString().trim())
            .putString("branch", etBranch.text.toString().trim().ifEmpty { "main" })
            .putString("sub", etSub.text.toString().trim())
            .putString("token", etToken.text.toString().trim())
            .putString("msg", etMsg.text.toString().trim().ifEmpty { "Upload from phone" })
            .apply()
    }

    private fun showFolder() {
        val u = folderUri
        tvFolder.text = if (u == null) "No folder chosen"
        else "Folder: " + (DocumentFile.fromTreeUri(this, u)?.name ?: u.toString())
    }

    private fun log(s: String) = runOnUiThread { tvLog.text = s }

    private fun startUpload() {
        val u = folderUri
        if (u == null) { log("Age folder choose koro"); return }
        val owner = prefs.getString("owner", "")!!
        val repo = prefs.getString("repo", "")!!
        val branch = prefs.getString("branch", "main")!!
        val token = prefs.getString("token", "")!!
        val msg = prefs.getString("msg", "Upload from phone")!!
        val base = prefs.getString("sub", "")!!.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        if (owner.isEmpty() || repo.isEmpty() || token.isEmpty()) {
            log("Username, repo ar token dite hobe"); return
        }
        btnUpload.isEnabled = false
        Thread {
            try {
                val root = DocumentFile.fromTreeUri(this, u) ?: throw IOException("Folder pawa jay ni")
                val files = ArrayList<Pair<String, DocumentFile>>()
                collect(root, base, files)
                if (files.isEmpty()) throw IOException("Folder faka")

                val api = "/repos/$owner/$repo"
                log("Branch porchi...")
                val ref = call(token, "GET", "$api/git/ref/heads/$branch", null)
                val parent = ref.getJSONObject("object").getString("sha")
                val baseTree = call(token, "GET", "$api/git/commits/$parent", null)
                    .getJSONObject("tree").getString("sha")

                val entries = JSONArray()
                var n = 0
                for ((path, f) in files) {
                    n++
                    log("Uploading $n/${files.size}\n$path")
                    val bytes = contentResolver.openInputStream(f.uri)?.use { it.readBytes() }
                        ?: throw IOException("Pora gelo na: $path")
                    val blob = call(token, "POST", "$api/git/blobs", JSONObject()
                        .put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
                        .put("encoding", "base64"))
                    entries.put(JSONObject().put("path", path).put("mode", "100644")
                        .put("type", "blob").put("sha", blob.getString("sha")))
                }
                log("Commit toiri hocche...")
                val tree = call(token, "POST", "$api/git/trees", JSONObject()
                    .put("base_tree", baseTree).put("tree", entries))
                val commit = call(token, "POST", "$api/git/commits", JSONObject()
                    .put("message", msg).put("tree", tree.getString("sha"))
                    .put("parents", JSONArray().put(parent)))
                call(token, "PATCH", "$api/git/refs/heads/$branch",
                    JSONObject().put("sha", commit.getString("sha")))
                log("Done! ${files.size} file upload hoyeche.\nhttps://github.com/$owner/$repo/tree/$branch")
            } catch (e: Exception) {
                log("Error: ${e.message}")
            } finally {
                runOnUiThread { btnUpload.isEnabled = true }
            }
        }.start()
    }

    private fun collect(dir: DocumentFile, prefix: String, out: MutableList<Pair<String, DocumentFile>>) {
        for (f in dir.listFiles()) {
            val name = f.name ?: continue
            if (f.isDirectory) {
                if (name == ".git") continue
                collect(f, "$prefix$name/", out)
            } else out.add("$prefix$name" to f)
        }
    }

    private fun call(token: String, method: String, path: String, json: JSONObject?): JSONObject {
        val body = json?.toString()?.toRequestBody("application/json".toMediaType())
        val req = Request.Builder().url("https://api.github.com$path")
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .method(method, body).build()
        client.newCall(req).execute().use { r ->
            val s = r.body?.string() ?: ""
            if (!r.isSuccessful) throw IOException("${r.code} ${s.take(200)}")
            return JSONObject(s)
        }
    }
}
