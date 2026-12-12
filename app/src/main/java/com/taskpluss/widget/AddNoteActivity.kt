package com.taskpluss.widget

import android.content.ClipboardManager
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class AddNoteActivity : AppCompatActivity() {
    private val scope = MainScope()
    private var groups: List<Pair<String?, String>>? = null
    private var createdNoteId: String? = null
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_add_note)

        val title = findViewById<EditText>(R.id.note_title)
        val body = findViewById<EditText>(R.id.note_body)
        val group = findViewById<Spinner>(R.id.note_group)
        val save = findViewById<Button>(R.id.save_note)
        val paste = findViewById<Button>(R.id.paste_note)
        val close = findViewById<Button>(R.id.close_note)
        val status = findViewById<TextView>(R.id.note_status)

        paste.setOnClickListener {
            val clipboard = getSystemService(ClipboardManager::class.java)
            val text = clipboard.primaryClip?.getItemAt(0)?.text
            if (text.isNullOrEmpty()) {
                Toast.makeText(this, "متنی در حافظهٔ کپی وجود ندارد", Toast.LENGTH_SHORT).show()
            } else {
                body.setText(text)
                body.setSelection(body.length())
                if (text.length > body.length()) {
                    Toast.makeText(this, "حداکثر ۲۰۰۰۰ نویسه در متن یادداشت قرار گرفت", Toast.LENGTH_LONG).show()
                }
            }
        }

        createdNoteId = savedInstanceState?.getString("createdNoteId")
        val token = Prefs.token(this)
        close.setOnClickListener { finish() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!saving) finish()
            }
        })

        if (token.isBlank()) {
            status.text = "ابتدا از تنظیمات وارد شوید"
            save.isEnabled = false
            return
        }

        fun noteRequest(action: String, data: JSONObject = JSONObject()): JSONObject {
            val response = ApiClient.noteOperation(token, action, data)
            check(response.optBoolean("success")) {
                response.optString("message").ifBlank { "عملیات یادداشت انجام نشد" }
            }
            return response
        }

        val restoredGroupId = savedInstanceState?.getString("groupId")
        // The spinner's positions can change between fetches. Restore the group by ID.
        group.isSaveEnabled = false
        fun loadGroups() {
            save.isEnabled = false
            group.isEnabled = false
            status.text = "در حال دریافت گروه‌های یادداشت…"
            scope.launch {
                try {
                    val options = withContext(Dispatchers.IO) {
                        val items = noteRequest("list").getJSONArray("groups")
                        buildList<Pair<String?, String>> {
                            add(null to "بدون گروه")
                            for (i in 0 until items.length()) {
                                val item = items.getJSONObject(i)
                                add(item.getString("id") to item.getString("name"))
                            }
                        }
                    }
                    groups = options
                    group.adapter = ArrayAdapter(this@AddNoteActivity, R.layout.spinner_item_vazir, options.map { it.second })
                        .apply { setDropDownViewResource(R.layout.spinner_dropdown_item_vazir) }
                    group.setSelection(options.indexOfFirst { it.first == restoredGroupId }.coerceAtLeast(0))
                    group.isEnabled = true
                    save.text = "ذخیره یادداشت"
                    status.text = ""
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status.text = "دریافت گروه‌ها ناموفق بود. ${e.message.orEmpty()}"
                    save.text = "دریافت دوباره گروه‌ها"
                } finally {
                    save.isEnabled = true
                }
            }
        }
        loadGroups()

        save.setOnClickListener {
            val options = groups
            if (options == null) {
                loadGroups()
                return@setOnClickListener
            }
            val selectedGroupId = options.getOrNull(group.selectedItemPosition)?.first
            val fields = JSONObject()
                .put("title", title.text.toString().trim())
                .put("group_id", selectedGroupId ?: JSONObject.NULL)
            val noteBody = body.text.toString()
            saving = true
            listOf(title, body, group, save, paste, close).forEach { it.isEnabled = false }
            status.text = "در حال ذخیره یادداشت…"
            scope.launch {
                try {
                    val existingId = createdNoteId
                    val noteId = existingId ?: withContext(Dispatchers.IO) {
                        noteRequest("createNote", fields).getJSONObject("item").getString("id")
                    }
                    createdNoteId = noteId
                    if (noteBody.isNotEmpty() || existingId != null) {
                        withContext(Dispatchers.IO) {
                            fields.put("id", noteId).put("body", noteBody)
                            noteRequest("updateNote", fields)
                        }
                    }
                    Toast.makeText(this@AddNoteActivity, "یادداشت ذخیره شد", Toast.LENGTH_SHORT).show()
                    finish()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    status.text = if (createdNoteId == null) {
                        "ذخیره یادداشت ناموفق بود. ${e.message.orEmpty()}"
                    } else {
                        "یادداشت ایجاد شد. برای ذخیرهٔ تغییرات دوباره تلاش کنید."
                    }
                } finally {
                    saving = false
                    listOf(title, body, group, save, paste, close).forEach { it.isEnabled = true }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("createdNoteId", createdNoteId)
        val group = findViewById<Spinner>(R.id.note_group)
        outState.putString("groupId", groups?.getOrNull(group.selectedItemPosition)?.first)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
