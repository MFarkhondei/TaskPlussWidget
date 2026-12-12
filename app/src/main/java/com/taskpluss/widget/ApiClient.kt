package com.taskpluss.widget

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import com.taskpluss.widget.model.GroupItem
import com.taskpluss.widget.model.TaskItem
import com.taskpluss.widget.model.WidgetCache

object ApiClient {

    private const val TIMEOUT = 60000
    private const val PAGE_SIZE = 40

    private const val WIDGET_API_URL = "https://task.mypluss.ir/TaskPluss/api/widget"

    data class Result(
        val success: Boolean,
        val message: String = "",
        val cache: WidgetCache? = null,
        val token: String? = null,
        val task: TaskItem? = null
    )

    private fun rpc(function: String, vararg args: Any): JSONObject {
        val payload = JSONObject()
            .put("fn", function)
            .put("args", JSONArray(args.toList()))
        val connection = (URL(WIDGET_API_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = TIMEOUT
            readTimeout = TIMEOUT
            doOutput = true
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
        }
        try {
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.outputStream.use { it.write(bytes) }
            val status = connection.responseCode
            if (function == "noteOperation" && status == 400) {
                error("سرویس یادداشت هنوز برای ویجت روی سرور فعال نیست")
            }
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            return try {
                JSONObject(response)
            } catch (_: org.json.JSONException) {
                error("پاسخ سرور نامعتبر است (HTTP $status)")
            }
        } finally {
            connection.disconnect()
        }
    }

    fun login(username: String, password: String): Result {
        return try {
            val obj = rpc("loginUser", username, password)
            if (obj.optBoolean("success", false) && obj.has("token")) {
                Result(true, "ورود موفق", token = obj.optString("token"))
            } else {
                Result(false, obj.optString("message", "ورود ناموفق"))
            }
        } catch (e: Exception) {
            Result(false, e.message ?: "خطای شبکه")
        }
    }

    fun fetchAll(token: String, selectedGroup: String): Result {
        if (token.isBlank()) return Result(false, "توکن خالی است — دوباره وارد شوید")

        var groupsMap = linkedMapOf<String, GroupItem>()
        var groupsError: String? = null
        var tasksError: String? = null
        var tasks = mutableListOf<TaskItem>()

        val groupsThread = Thread {
            try {
                val groupsObj = rpc("getGroupsForUser", token)
                if (!groupsObj.optBoolean("success", true)) {
                    groupsError = groupsObj.optString("message", "خطا در گروه‌ها")
                    return@Thread
                }
                val gObj = groupsObj.optJSONObject("groups")
                if (gObj != null) {
                    val keys = gObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val g = gObj.getJSONObject(k)
                        groupsMap[k] = GroupItem(
                            key = k,
                            name = g.optString("name", k),
                            color = g.optString("color", "#5B6B7A")
                        )
                    }
                }
            } catch (e: Exception) {
                groupsError = e.message ?: "خطا در گروه‌ها"
            }
        }

        val tasksThread = Thread {
            try {
                tasks = fetchAllTasks(token)
            } catch (e: Exception) {
                tasksError = e.message ?: "خطا در تسک‌ها"
            }
        }

        groupsThread.start()
        tasksThread.start()
        groupsThread.join()
        tasksThread.join()

        if (!groupsMap.containsKey("none")) {
            groupsMap["none"] = GroupItem("none", "بدون گروه")
        }

        if (tasksError != null && tasks.isEmpty()) {
            return Result(false, tasksError ?: groupsError ?: "خطای شبکه")
        }

        val warn = listOfNotNull(groupsError, tasksError).joinToString(" | ")
        return Result(
            true,
            if (warn.isBlank()) "موفق (${tasks.size})" else "ناقص: $warn",
            cache = WidgetCache(
                tasks = tasks,
                groups = groupsMap,
                selectedGroupKey = selectedGroup,
                updatedAt = nowTime(),
                offline = false
            )
        )
    }

    private fun fetchAllTasks(token: String): MutableList<TaskItem> {
        val tasks = mutableListOf<TaskItem>()
        val seenIds = mutableSetOf<String>()
        var page = 0
        var totalHint = -1
        while (page < 200) {
            val resp = requestTasksPage(token, page = page, limit = PAGE_SIZE)
            if (totalHint < 0 && resp.total > 0) totalHint = resp.total
            appendTasks(tasks, seenIds, resp.tasks)
            if (!resp.hasMore || resp.tasks.isEmpty()) break
            if (totalHint > 0 && tasks.size >= totalHint) break
            page++
        }
        return tasks
    }

    private data class TasksPage(val tasks: List<TaskItem>, val hasMore: Boolean, val total: Int)

    private fun requestTasksPage(token: String, page: Int, limit: Int): TasksPage {
        val obj = rpc("getTasksPage", token, page * limit, limit)
        if (!obj.optBoolean("success", true)) {
            throw Exception(obj.optString("message", "خطا در دریافت تسک‌ها"))
        }
        val arr = obj.optJSONArray("tasks") ?: JSONArray()
        val list = ArrayList<TaskItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.add(
                TaskItem(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    status = o.optString("status", "todo"),
                    priority = o.optInt("priority", 0),
                    date = o.optString("date"),
                    created = o.optString("created"),
                    group = o.optString("group", "none"),
                    notes = o.optString("notes")
                )
            )
        }
        val total = obj.optInt("total", -1)
        val hasMore = when {
            obj.has("hasMore") -> obj.optBoolean("hasMore")
            total >= 0 -> (page * limit + list.size) < total
            else -> list.size >= limit
        }
        return TasksPage(list, hasMore, total)
    }

    private fun appendTasks(out: MutableList<TaskItem>, seen: MutableSet<String>, incoming: List<TaskItem>) {
        for (t in incoming) {
            if (t.id.isNotBlank() && seen.add(t.id)) out.add(t)
        }
    }

    fun addTask(
        token: String,
        title: String,
        status: String = "todo",
        priority: Int = 0,
        group: String = "none",
        date: String = "",
        notes: String = ""
    ): Result {
        return try {
            val created = JalaliUtils.nowTehranJalaliString()
            val id = JalaliUtils.newTaskId()
            val cleanTitle = title.trim()
            val cleanStatus = status.ifBlank { "todo" }
            val g = if (group.isBlank()) "none" else group
            val task = JSONObject().apply {
                put("id", id)
                put("title", cleanTitle)
                put("status", cleanStatus)
                put("priority", priority)
                put("date", date)
                put("created", created)
                put("group", g)
                put("tags", JSONArray())
                put("notes", notes)
                put("mainTask", JSONObject.NULL)
                put("subtasks", JSONArray())
                put("doingAt", if (cleanStatus == "doing") created else "")
                put("doneAt", if (cleanStatus == "done") created else "")
            }
            val obj = rpc("addTask", token, task.toString())
            if (obj.optBoolean("success", false)) {
                Result(
                    true, "تسک اضافه شد ($created)",
                    task = TaskItem(
                        id = id, title = cleanTitle, status = cleanStatus,
                        priority = priority, date = date, created = created,
                        group = g, notes = notes
                    )
                )
            } else {
                Result(false, obj.optString("message", "خطا در افزودن"))
            }
        } catch (e: Exception) {
            Result(false, e.message ?: "خطای شبکه")
        }
    }

    fun noteOperation(token: String, action: String, data: JSONObject): JSONObject =
        rpc("noteOperation", token, action, data)

    fun updateTaskFull(token: String, task: TaskItem): Result {
        return try {
            val taskJson = JSONObject().apply {
                put("id", task.id)
                put("title", task.title)
                put("status", task.status.ifBlank { "todo" })
                put("priority", task.priority)
                put("date", task.date)
                put("created", task.created.ifBlank { JalaliUtils.nowTehranJalaliString() })
                put("group", if (task.group.isBlank()) "none" else task.group)
                put("tags", JSONArray())
                put("notes", task.notes)
                put("mainTask", JSONObject.NULL)
                put("subtasks", JSONArray())
                put("doingAt", "")
                put("doneAt", if (task.status == "done") JalaliUtils.nowTehranJalaliString() else "")
            }
            val obj = rpc("updateTask", token, taskJson.toString())
            if (obj.optBoolean("success", false)) Result(true, "ذخیره شد", task = task)
            else Result(false, obj.optString("message", "خطا در ذخیره"))
        } catch (e: Exception) {
            Result(false, e.message ?: "خطای شبکه")
        }
    }

    fun toggleTaskDone(token: String, task: TaskItem): Result {
        return try {
            val newStatus = if (task.status == "done") "todo" else "done"
            val stamp = JalaliUtils.nowTehranJalaliString()
            val taskJson = JSONObject().apply {
                put("id", task.id)
                put("title", task.title)
                put("status", newStatus)
                put("priority", task.priority)
                put("date", task.date)
                put("created", task.created.ifBlank { stamp })
                put("group", if (task.group.isBlank()) "none" else task.group)
                put("tags", JSONArray())
                put("notes", task.notes)
                put("mainTask", JSONObject.NULL)
                put("subtasks", JSONArray())
                if (newStatus == "done") put("doneAt", stamp) else put("doneAt", "")
            }
            val obj = rpc("updateTask", token, taskJson.toString())
            if (obj.optBoolean("success", false)) Result(true, "وضعیت به‌روز شد")
            else Result(false, obj.optString("message", "خطا"))
        } catch (e: Exception) {
            Result(false, e.message ?: "خطای شبکه")
        }
    }

    /** حذف واقعی مطابق بک‌اند: action=deleteTask و data.id */
    fun deleteTask(token: String, taskId: String): Result {
        return try {
            val obj = rpc("deleteTask", token, taskId)
            if (obj.optBoolean("success", false)) Result(true, "حذف شد")
            else Result(false, obj.optString("message", "خطا در حذف"))
        } catch (e: Exception) {
            Result(false, e.message ?: "خطای شبکه")
        }
    }

    private fun nowTime(): String = JalaliUtils.nowTehranJalaliString()
}
