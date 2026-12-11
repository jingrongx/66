package com.lvyoubao.app.ui.update

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lvyoubao.app.TravelApp
import com.lvyoubao.app.data.AutoUpdater
import com.lvyoubao.app.data.UpdateChecker
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

/**
 * 更新页的 VM：全部逻辑都在应用级单例 [AutoUpdater]（启动即查+30 分钟轮询+自动后台下载），
 * 这里只做薄代理——手动检查/下载/取消/安装与后台自动流程共用一条流水线，绝不双下载。
 */
class UpdateViewModel(app: TravelApp) : ViewModel() {

    private val repo = app.settingsRepository

    init {
        AutoUpdater.start(app)
    }

    val ui: StateFlow<AutoUpdater.State> = AutoUpdater.state

    /** 下载线路：gitee（默认）/ github（加速代理）/ auto（自动切换） */
    val source: StateFlow<String> = repo.settings.map { it.updateSource }
        .stateIn(viewModelScope, SharingStarted.Eagerly, UpdateChecker.SOURCE_GITEE)

    fun setSource(value: String) {
        if (value !in UpdateChecker.SOURCES || value == source.value) return
        viewModelScope.launch {
            repo.save(repo.settings.first().copy(updateSource = value))
            AutoUpdater.reloadSource()
        }
    }

    /** 启动时的静默检查：流水线本身已经在轮询，这里只是兜底触发（幂等） */
    fun autoCheck() = AutoUpdater.checkNow(manual = false)

    /** 更新页里的手动检查：结果与错误都展示 */
    fun manualCheck() = AutoUpdater.checkNow(manual = true)

    fun download() = AutoUpdater.downloadNow()

    fun cancelDownload() = AutoUpdater.cancelDownload()

    fun install(context: Context) = AutoUpdater.install(context)
}
