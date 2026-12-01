package com.kakario.liverecorder

import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import org.apache.commons.net.ftp.FTPClient
import java.io.File

/**
 * NAS '_변환대기' 처리.
 * - 인코딩폰(전담): 계속 하나씩 가져가 변환.
 * - 도우미(녹화폰 등): 자기 할 일이 0개이고 충전 중이거나 배터리 50% 이상, 동시 녹화 3개 이하일 때만 한 개씩.
 * 같은 파일을 두 폰이 가져가지 않게, 가져갈 때 NAS 안에서 '_변환대기/_작업중/폰/' 으로 먼저 옮김(먼저 옮긴 폰이 주인).
 * 3시간 넘게 '_작업중'에 남은 파일(하던 폰이 꺼짐)은 다시 '_변환대기'로 돌려놓음.
 * 받기 → H.265 변환 → 원래 폴더에 올리고 크기 확인 → '_작업중' 원본 지움.
 */
object Encoder {
    const val DIR = "_변환대기"
    private const val WORK = "_작업중"
    private const val STALE_MS = 3 * 60 * 60_000L
    @Volatile var active = false; private set
    @Volatile var currentName: String? = null; private set
    @Volatile var stage = ""; private set
    @Volatile var percent = 0; private set
    @Volatile private var thread: Thread? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("main", Context.MODE_PRIVATE)
    fun on(ctx: Context) = prefs(ctx).getBoolean("encoderMode", false)
    fun set(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("encoderMode", v).apply()
        if (v) start(ctx)
    }
    fun helpOn(ctx: Context) = prefs(ctx).getBoolean("helpEncode", true)
    fun setHelp(ctx: Context, v: Boolean) {
        prefs(ctx).edit().putBoolean("helpEncode", v).apply()
        if (v) start(ctx)
    }
    private fun tag(ctx: Context): String {
        val p = prefs(ctx)
        p.getString("encTag", null)?.let { return it }
        val t = (android.os.Build.MODEL.replace(Regex("[^A-Za-z0-9-]"), "") + "-" + (1000..9999).random())
        p.edit().putString("encTag", t).apply()
        return t
    }

    fun status(): String = currentName?.let { "$stage ${percent}% · $it" } ?: "변환대기 처리: 기다리는 중"

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        if (!(on(app) || helpOn(app)) || !FtpConfig.ready(app) || BuildConfig.LAB) return
        synchronized(this) {
            if (thread?.isAlive == true) return
            if (on(app)) {
                active = true
                try { app.startForegroundService(Intent(app, RecordService::class.java).setAction(RecordService.ACTION_UPLOAD)) } catch (_: Exception) {}
            }
            thread = Thread({ loop(app) }, "encoder").also { it.start() }
        }
    }

    /** 도우미로 일해도 되는 상태인지 (자기 일 먼저) */
    private fun canHelp(ctx: Context): Boolean {
        if (Tidy.busy() || Uploader.pendingCount(ctx) > 0) return false
        if (RecordService.fileStates().size > 3) return false
        val bm = ctx.getSystemService(BatteryManager::class.java) ?: return false
        return bm.isCharging || bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) >= 50
    }

    private fun loop(ctx: Context) {
        if (on(ctx)) RecordService.addLog("인코딩폰 시작: NAS '$DIR' 폴더를 확인합니다")
        var empty = 0
        try {
            while (on(ctx) || helpOn(ctx)) {
                val dedicated = on(ctx)
                if (!dedicated && !canHelp(ctx)) { Thread.sleep(2 * 60_000); continue }
                val did = try {
                    active = true
                    if (dedicated) Awake.hold(ctx, "encode", true)
                    once(ctx, dedicated)
                } catch (e: Exception) {
                    RecordService.addLog("변환대기 처리 오류(잠시 뒤 다시): ${e.message}"); false
                } finally {
                    currentName = null; stage = ""; percent = 0
                    if (!dedicated) { active = false; Awake.hold(ctx, "encode", false) }
                }
                if (did) empty = 0 else empty++
                // 할 게 없으면: 전담은 1분, 도우미는 점점 길게(최대 15분)
                if (!did) Thread.sleep(if (dedicated) 60_000L else minOf(15, 2 * empty).toLong() * 60_000L)
            }
        } finally {
            Awake.hold(ctx, "encode", false)
            active = false
            synchronized(this) { thread = null }
            if (on(ctx)) RecordService.addLog("인코딩폰 멈춤")
        }
    }

    /** rel: '_변환대기' 아래 원래 폴더 경로(스트리머/티켓방 등) */
    private class Remote(val dir: String, val rel: String, val name: String, val size: Long, val time: Long)

    private fun listMp4(f: FTPClient, root: String, skipWork: Boolean): List<Remote> {
        val list = ArrayList<Remote>()
        fun walk(dir: String, rel: String, depth: Int) {
            for (x in f.listFiles(dir) ?: emptyArray()) {
                val n = x.name.substringAfterLast('/')
                if (n == "." || n == "..") continue
                if (x.isDirectory) { if (depth < 4 && !(skipWork && depth == 0 && n == WORK)) walk("$dir/$n", if (rel.isEmpty()) n else "$rel/$n", depth + 1) }
                else if (x.isFile && n.lowercase().endsWith(".mp4")) list.add(Remote(dir, rel, n, x.size, x.timestamp?.timeInMillis ?: 0L))
            }
        }
        walk(root, "", 0)
        return list
    }

    /** 하나 처리하면 true, 할 게 없으면 false */
    private fun once(ctx: Context, dedicated: Boolean): Boolean {
        val base = FtpConfig.folder(ctx).trimEnd('/')
        val root = "$base/$DIR"
        val me = tag(ctx)
        val myWork = "$root/$WORK/$me"
        var f = Uploader.connect(ctx)
        val job: Remote
        try {
            // 0. '_작업중' 정리: 내 것(앱이 꺼졌다 켜짐)은 이어서, 남의 것 중 3시간 넘은 건 돌려놓음
            val now = System.currentTimeMillis()
            val working = listMp4(f, "$root/$WORK", false)
            val mine = working.filter { it.rel == me || it.rel.startsWith("$me/") }
            for (w in working) {
                if (w in mine) continue
                // 가져간 시각은 옆에 둔 '.claim' 표시 파일로 판단 (서버 시간 기준, 모르면 돌려놓지 않음)
                val claimed = try { f.mlistFile("${w.dir}/${w.name}.claim")?.timestamp?.timeInMillis } catch (_: Exception) { null } ?: continue
                if (now - claimed > STALE_MS) {
                    f.deleteFile("${w.dir}/${w.name}.claim")
                    val origRel = w.rel.substringAfter('/', "")
                    val back = if (origRel.isEmpty()) root else "$root/$origRel"
                    Uploader.mkdirs(f, back)
                    if (f.rename("${w.dir}/${w.name}", "$back/${w.name}")) RecordService.addLog("다른 폰이 3시간 넘게 못 끝낸 변환대기 파일을 다시 돌려놓음: ${w.name}")
                }
            }
            val resumed = mine.minByOrNull { Tidy.timeKey(it.name) }
            if (resumed != null) {
                job = resumed
            } else {
                // 1. 할 일 찾기 (오래된 것부터) → 내 '_작업중'으로 옮겨서 주인 되기
                val cands = listMp4(f, root, true).sortedBy { Tidy.timeKey(it.name) }
                var got: Remote? = null
                for (c in cands) {
                    val dest = if (c.rel.isEmpty()) myWork else "$myWork/${c.rel}"
                    Uploader.mkdirs(f, dest)
                    if (f.rename("${c.dir}/${c.name}", "$dest/${c.name}")) {
                        try { f.storeFile("$dest/${c.name}.claim", java.io.ByteArrayInputStream(me.toByteArray())) } catch (_: Exception) {}
                        got = Remote(dest, "$me/${c.rel}".trimEnd('/'), c.name, c.size, now); break
                    }
                    // 실패 = 다른 폰이 먼저 가져감 → 다음 파일
                }
                job = got ?: return false
                RecordService.addLog((if (dedicated) "인코딩폰" else "쉬는 동안 변환 돕기") + ": 가져옴 ${job.name} (${job.size / 1024 / 1024}MB)")
            }
        } finally { quit(f) }
        val origRel = job.rel.substringAfter('/', "")   // 내 태그 뒤 = 원래 폴더
        val finalDir = if (origRel.isEmpty()) base else "$base/$origRel"
        val origDir = if (origRel.isEmpty()) root else "$root/$origRel"   // 한국어 자막이 함께 있던 곳

        // 2. 받기
        currentName = job.name; stage = "받는 중"; percent = 0
        val work = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "encoder").apply { mkdirs() }
        work.listFiles()?.forEach { it.delete() }
        val free = work.usableSpace
        if (free < job.size * 2 + 500L * 1024 * 1024) throw Exception("폰 저장공간 부족 (${free / 1024 / 1024}MB 남음)")
        val src = File(work, job.name); val out = File(work, "out_" + job.name)
        f = Uploader.connect(ctx)
        try {
            val ins = f.retrieveFileStream("${job.dir}/${job.name}") ?: throw Exception("받기 실패 (${f.replyString.trim()})")
            var done = 0L
            ins.use { i -> src.outputStream().use { o ->
                val buf = ByteArray(256 * 1024)
                while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n; if (job.size > 0) percent = (done * 100 / job.size).toInt() }
            } }
            if (!f.completePendingCommand()) throw Exception("받기 마무리 실패")
        } finally { quit(f) }
        if (job.size > 0 && src.length() != job.size) throw Exception("받은 크기가 달라요 (${src.length()} / ${job.size})")

        // 3. 변환 (그래픽 칩 안 거치는 직접 변환)
        stage = "변환 중"; percent = 0
        val t0 = System.currentTimeMillis()
        val err = Direct.run(src, out, bitrateFor(src), { p -> percent = p }, { !(on(ctx) || helpOn(ctx)) })
        f = Uploader.connect(ctx)
        try {
            Uploader.mkdirs(f, finalDir)
            if (err != null) {
                if (err == "취소됨") return true   // 꺼짐: 내 '_작업중'에 그대로 두고 나중에 이어서
                // 변환이 안 되면 원본 그대로 원래 폴더로 옮김 (NAS 안에서 이름만 바꿈, 다시 올리지 않음)
                f.deleteFile("$finalDir/${job.name}")
                if (!f.rename("${job.dir}/${job.name}", "$finalDir/${job.name}")) throw Exception("원본 옮기기 실패")
                f.deleteFile("${job.dir}/${job.name}.claim")
                moveAss(f, origDir, job.name, finalDir)
                RecordService.addLog("변환대기: 변환 안 됨($err) → 원본 그대로 원래 폴더로: ${job.name}")
                return true
            }
            // 4. 올리기 (.part로 올린 뒤 크기 확인하고 진짜 이름으로)
            stage = "올리는 중"; percent = 0
            val part = "$finalDir/${job.name}.part"
            out.inputStream().use { i ->
                val os = f.storeFileStream(part) ?: throw Exception("올리기 실패 (${f.replyString.trim()})")
                var done = 0L; val total = out.length()
                os.use { o ->
                    val buf = ByteArray(256 * 1024)
                    while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); done += n; percent = (done * 100 / total).toInt() }
                }
                if (!f.completePendingCommand()) throw Exception("올리기 마무리 실패")
            }
            if (size(f, part) != out.length()) throw Exception("올린 크기가 달라요")
            f.deleteFile("$finalDir/${job.name}")
            if (!f.rename(part, "$finalDir/${job.name}")) throw Exception("서버에서 이름 바꾸기 실패")
            if (size(f, "$finalDir/${job.name}") != out.length()) throw Exception("최종 확인 실패")
            // 5. 다 확인됐으니 '_작업중' 원본 지움, 한국어 자막도 같이 옮김
            f.deleteFile("${job.dir}/${job.name}")
            f.deleteFile("${job.dir}/${job.name}.claim")
            moveAss(f, origDir, job.name, finalDir)
        } finally { quit(f) }
        val min = (System.currentTimeMillis() - t0) / 60000
        RecordService.addLog("변환대기: 변환 완료 ${job.size / 1024 / 1024}MB → ${out.length() / 1024 / 1024}MB (${min}분): ${job.name}")
        src.delete(); out.delete()
        return true
    }

    private fun moveAss(f: FTPClient, fromDir: String, video: String, finalDir: String) {
        val ass = video.substringBeforeLast('.') + ".ass"
        if (size(f, "$fromDir/$ass") > 0) { f.deleteFile("$finalDir/$ass"); f.rename("$fromDir/$ass", "$finalDir/$ass") }
    }

    /** 원본 영상 비트레이트의 55% (녹화폰 변환과 같은 기준) */
    private fun bitrateFor(src: File): Int = try {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(src.absolutePath)
            val ms = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            if (ms > 5000) {
                val v = (src.length() * 8 * 1000 / ms - 160_000).coerceAtLeast(150_000)
                (v * 55 / 100).coerceIn(150_000, minOf(v, 8_000_000)).toInt()
            } else 2_000_000
        } finally { r.release() }
    } catch (_: Exception) { 2_000_000 }

    private fun size(f: FTPClient, path: String): Long = try {
        f.mlistFile(path)?.size ?: f.listFiles(path)?.firstOrNull()?.size ?: -1
    } catch (_: Exception) { -1 }

    private fun quit(f: FTPClient) {
        try { f.logout() } catch (_: Exception) {}
        try { f.disconnect() } catch (_: Exception) {}
    }
}
