package com.nmoi.agent

import android.app.Application
import com.nmoi.agent.ui.BackupImport
import com.nmoi.agent.ui.NLog
import com.nmoi.agent.ui.SvsRuntime

/**
 * 进程级初始化（D596）。
 *
 * 导入的库要换进来，必须在**这个进程第一次碰库之前**——`MainActivity.onCreate`
 * 不够：定时任务的 `BroadcastReceiver`、终端服务都可能先于 Activity 把库打开。
 * `Application.onCreate` 是进程里最早的一处，且 Activity 重建（旋转、换图标 alias）
 * 不会再走这里。
 *
 * 换库那一步本身有进程级幂等（[BackupImport.applyPendingDatabase]），
 * `MainActivity` 里仍保留调用作为兜底。
 */
class NmoiApp : Application() {
    override fun onCreate() {
        super.onCreate()
        NLog.init(this)
        val swept = BackupImport.sweepCache(cacheDir)
        if (swept > 0) NLog.i("Storage", "清掉了 $swept 个上次没删干净的中间目录")
        // 上一次覆盖导入没写完的回滚副本（D630）：要在换库之前跑，回滚会连
        // 这次落的 pending 库一起撤掉。
        val rolledBack = BackupImport.recoverRollback(this)
        if (rolledBack != null) NLog.i("Storage", rolledBack)
        val restored = BackupImport.applyPendingDatabase(filesDir, this)
        if (restored != null) NLog.i("Storage", restored)
        // 唱歌引擎（D637）：选中了声库且 libonnxruntime.so 在就初始化 ONNX 运行时，
        // 写好 `voice/svs/runtime.json`；缺一样就删掉它（灰的判据是"有没有东西可跑"）。
        runCatching { SvsRuntime.refresh(this) }
            .onFailure { NLog.i("Voice", "唱歌引擎初始化失败：${it.message ?: it.javaClass.simpleName}") }
    }
}
