package com.nmoi.agent.ui

import android.content.Context
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp

/**
 * 「应用设置」页（0.15m）。
 *
 * 这里放的是**装在这台手机上**的偏好，不是某个模型、也不是某个助手的配置：
 * 那两类各有自己的页（模型编辑、助手编辑），混在一起用户会不知道"改了影响谁"。
 *
 * 两项：
 *
 * - **允许生成新版本**（D185）：重试时把结果记成一版新的；关着就覆盖当前这一版。
 * - **默认上下文窗口**：模型自己没填窗口时，压缩判据拿它当分母。
 *   这一项存在的前提是"没填也要算"——用户 2026-10-31 定的。
 */
/** 应用设置的四个子页：生成 / 上下文 / 图片 / 界面。一页一件事，行高 52。 */
private enum class SettingsSection(val title: String) {
    Generation("生成"),
    Context("上下文"),
    Images("图片"),
    Ui("界面"),
}

@Composable
internal fun AppSettingsScreen(
    context: Context,
    onBack: () -> Unit,
    /** 进「tokenizer 词表」那一页（D438）。一页一件事：那一页只管条目与词表。 */
    onOpenTokenizers: () -> Unit = {},
    /** 进「技能」那一页（D444）。 */
    onOpenSkills: () -> Unit = {},
) {
    var allowNewVersion by remember { mutableStateOf(AppSettings.allowNewVersion(context)) }
    // 失败自动重试（D513）：默认关。开着时 core 会按出厂那张表等一会儿再发（最长 180 s）。
    var regenOld by remember { mutableStateOf(AppSettings.regenOldMessage(context)) }
    var windowText by remember {
        mutableStateOf(AppSettings.defaultContextWindow(context).toString())
    }
    var notice by remember { mutableStateOf<String?>(null) }
    var compress by remember { mutableStateOf(AppSettings.imageCompress(context)) }
    var longText by remember { mutableStateOf(AppSettings.imageLongEdge(context).toString()) }
    var shortText by remember { mutableStateOf(AppSettings.imageShortEdge(context).toString()) }
    var qualityText by remember { mutableStateOf(AppSettings.imageQuality(context).toString()) }
    var roundsText by remember { mutableStateOf(AppSettings.maxRounds(context).toString()) }
    // 技能描述截断（D554）：0 = 不截断，默认就是 0。
    var skillCharsText by remember {
        mutableStateOf(AppSettings.skillDescriptionChars(context).toString())
    }
    // 导入体积上限（D567）：0 = 不限制，默认就是 0。
    var importLimitText by remember {
        mutableStateOf(AppSettings.importLimitMb(context).toString())
    }
    var imageLimitText by remember { mutableStateOf(AppSettings.imageLimit(context).toString()) }
    // 视频 / 音频各自的上限（D526）：与图片是三个独立的数，不共用一个。
    var videoLimitText by remember { mutableStateOf(AppSettings.videoLimit(context).toString()) }
    var audioLimitText by remember { mutableStateOf(AppSettings.audioLimit(context).toString()) }
    // 图片模式（D270）：直发 / 路径信息。
    var imageMode by remember { mutableStateOf(AppSettings.imageMode(context)) }
    // 临时多留几张（D272）。
    var imageTempText by remember { mutableStateOf(AppSettings.imageTempLimit(context).toString()) }
    // 多媒体上下文总占用上限（MB，0 = 不限制，D652）。
    var mediaTotalText by remember { mutableStateOf(AppSettings.mediaTotalMb(context).toString()) }
    // 阻塞当前会话访问无关会话的文件（D652）：默认开。
    var blockUnrelated by remember { mutableStateOf(AppSettings.blockUnrelatedSessions(context)) }
    // 压缩的两条线与输出预留（D274）：界面上是百分数，存的是 0–1。
    var suggestText by remember { mutableStateOf(percentText(AppSettings.suggestLine(context))) }
    var absoluteText by remember { mutableStateOf(percentText(AppSettings.absoluteLine(context))) }
    // 自动压缩（D326）：默认关，只在绝对线动手。
    var autoCompress by remember { mutableStateOf(AppSettings.autoCompress(context)) }
    // 每条用户消息末尾带发送时间（D642）。
    var appendSendTime by remember { mutableStateOf(AppSettings.appendSendTime(context)) }
    var reserveText by remember { mutableStateOf(AppSettings.reserveOutput(context).toString()) }
    // 上下文档位与内容形态阈值（D275）。
    var contextMode by remember { mutableStateOf(AppSettings.contextMode(context)) }
    var smallText by remember { mutableStateOf(routerText(context, "context.router.small", AppSettings.DEFAULT_ROUTER_SMALL)) }
    var largeText by remember { mutableStateOf(routerText(context, "context.router.large", AppSettings.DEFAULT_ROUTER_LARGE)) }
    var hugeText by remember { mutableStateOf(routerText(context, "context.router.huge", AppSettings.DEFAULT_ROUTER_HUGE)) }
    var headText by remember { mutableStateOf(routerText(context, "context.router.head", AppSettings.DEFAULT_ROUTER_HEAD)) }
    var tailText by remember { mutableStateOf(routerText(context, "context.router.tail", AppSettings.DEFAULT_ROUTER_TAIL)) }
    // 当前在哪一页（`null` = 索引页）+ 搜索词（D276）。
    var section by remember { mutableStateOf<SettingsSection?>(null) }
    var refreshText by remember { mutableStateOf(AppSettings.uiRefreshMs(context).toString()) }
    // 输入框自动保存（D277 / S2）：停手 **100 ms** 就写，不用再点"用这个值"。
    //
    // 每一行自己判"这个数合不合法"——不合法就当没改，用户继续打字时不会把半截数字
    // 写进去；与盘上那一份相同就不写（只打开不编辑 = 写入 0 次）。
    // 离开页面前把还没落下的那一份立刻 flush 掉，最后一字不丢。
    fun applyWindow() {
        val value = windowText.trim().toIntOrNull()?.takeIf { it > 0 } ?: return
        if (value != AppSettings.defaultContextWindow(context)) {
            AppSettings.setDefaultContextWindow(context, value)
        }
    }
    fun applyRounds() {
        val value = roundsText.trim().toIntOrNull()?.takeIf { it in 0..10_000 } ?: return
        if (value != AppSettings.maxRounds(context)) AppSettings.setMaxRounds(context, value)
    }
    // 导入体积上限（D567）：同样**空着不写**（清空是"正在改"的中间状态）。
    fun applyImportLimit() {
        val value = importLimitText.trim().toIntOrNull()
            ?.takeIf { it in 0..AppSettings.MAX_IMPORT_LIMIT_MB } ?: return
        if (value != AppSettings.importLimitMb(context)) AppSettings.setImportLimitMb(context, value)
    }
    // 技能描述截断（D554）：**空着不写**。清空输入框是一个中间状态——
    // 用户可能正要把 160 改成 40，清空那一下不该被记成"0"（那会顺手把截断关掉）。
    fun applySkillChars() {
        val value = skillCharsText.trim().toIntOrNull()
            ?.takeIf { it in 0..AppSettings.MAX_SKILL_DESCRIPTION_CHARS } ?: return
        if (value != AppSettings.skillDescriptionChars(context)) {
            AppSettings.setSkillDescriptionChars(context, value)
        }
    }
    fun applyImageLimit() {
        val value = imageLimitText.trim().toIntOrNull()
            ?.takeIf { it in 1..AppSettings.MAX_IMAGE_LIMIT } ?: return
        if (value != AppSettings.imageLimit(context)) AppSettings.setImageLimit(context, value)
    }
    fun applyVideoLimit() {
        val value = videoLimitText.trim().toIntOrNull()
            ?.takeIf { it in 1..AppSettings.MAX_IMAGE_LIMIT } ?: return
        if (value != AppSettings.videoLimit(context)) AppSettings.setVideoLimit(context, value)
    }
    fun applyAudioLimit() {
        val value = audioLimitText.trim().toIntOrNull()
            ?.takeIf { it in 1..AppSettings.MAX_IMAGE_LIMIT } ?: return
        if (value != AppSettings.audioLimit(context)) AppSettings.setAudioLimit(context, value)
    }
    fun applyImageTemp() {
        val value = imageTempText.trim().toIntOrNull()
            ?.takeIf { it in 0..AppSettings.MAX_IMAGE_LIMIT } ?: return
        if (value != AppSettings.imageTempLimit(context)) AppSettings.setImageTempLimit(context, value)
    }
    fun applyMediaTotal() {
        val value = mediaTotalText.trim().toIntOrNull()
            ?.takeIf { it in 0..AppSettings.MAX_MEDIA_TOTAL_MB } ?: return
        if (value != AppSettings.mediaTotalMb(context)) AppSettings.setMediaTotalMb(context, value)
    }
    fun applySuggest() {
        val value = parsePercent(suggestText)?.takeIf { it in 30.0..95.0 } ?: return
        if (kotlin.math.abs(value / 100 - AppSettings.suggestLine(context)) > 1e-4) {
            AppSettings.setSuggestLine(context, value / 100)
        }
    }
    fun applyAbsolute() {
        val value = parsePercent(absoluteText)?.takeIf { it in 40.0..99.0 } ?: return
        if (kotlin.math.abs(value / 100 - AppSettings.absoluteLine(context)) > 1e-4) {
            AppSettings.setAbsoluteLine(context, value / 100)
        }
    }
    fun applyReserve() {
        val value = reserveText.trim().toIntOrNull()
            ?.takeIf { it == 0 || it in AppSettings.MIN_RESERVE..AppSettings.MAX_RESERVE } ?: return
        if (value != AppSettings.reserveOutput(context)) AppSettings.setReserveOutput(context, value)
    }
    fun applyRefresh() {
        val value = refreshText.trim().toIntOrNull()
            ?.takeIf { it in AppSettings.MIN_UI_REFRESH..AppSettings.MAX_UI_REFRESH } ?: return
        if (value != AppSettings.uiRefreshMs(context)) AppSettings.setUiRefreshMs(context, value)
    }
    fun applyImageSize() {
        val long = longText.trim().toIntOrNull()
        val short = shortText.trim().toIntOrNull()
        val quality = qualityText.trim().toIntOrNull()
        if (long != null && long > 0 && short != null && short > 0 &&
            quality != null && quality in 1..100
        ) {
            if (long != AppSettings.imageLongEdge(context)) {
                AppSettings.setImageLongEdge(context, long)
            }
            if (short != AppSettings.imageShortEdge(context)) {
                AppSettings.setImageShortEdge(context, short)
            }
            if (quality != AppSettings.imageQuality(context)) {
                AppSettings.setImageQuality(context, quality)
            }
        }
    }
    fun applyRouter() {
        val small = smallText.trim().toIntOrNull()
        val large = largeText.trim().toIntOrNull()
        val huge = hugeText.trim().toIntOrNull()
        val head = headText.trim().toIntOrNull()
        val tail = tailText.trim().toIntOrNull()
        // 三个阈值必须递增：不递增就当没改，别写一个"大的比小的小"的配置进去。
        if (small != null && large != null && huge != null && head != null && tail != null &&
            small <= large && large <= huge && head >= 0 && tail >= 0
        ) {
            val pairs = listOf(
                "context.router.small" to (small to AppSettings.DEFAULT_ROUTER_SMALL),
                "context.router.large" to (large to AppSettings.DEFAULT_ROUTER_LARGE),
                "context.router.huge" to (huge to AppSettings.DEFAULT_ROUTER_HUGE),
                "context.router.head" to (head to AppSettings.DEFAULT_ROUTER_HEAD),
                "context.router.tail" to (tail to AppSettings.DEFAULT_ROUTER_TAIL),
            )
            for ((key, pair) in pairs) {
                val (value, fallback) = pair
                if (value != AppSettings.routerValue(context, key, fallback)) {
                    AppSettings.setRouterValue(context, key, value)
                }
            }
        }
    }
    fun flushFields() {
        applyWindow()
        applyRounds()
        applyImportLimit()
        applySkillChars()
        applyImageLimit()
        applyVideoLimit()
        applyAudioLimit()
        applyImageTemp()
        applyMediaTotal()
        applySuggest()
        applyAbsolute()
        applyReserve()
        applyRefresh()
        applyImageSize()
        applyRouter()
    }
    LaunchedEffect(windowText) { delay(100); applyWindow() }
    LaunchedEffect(roundsText) { delay(100); applyRounds() }
    LaunchedEffect(importLimitText) { delay(100); applyImportLimit() }
    LaunchedEffect(skillCharsText) { delay(100); applySkillChars() }
    LaunchedEffect(imageLimitText) { delay(100); applyImageLimit() }
    LaunchedEffect(videoLimitText) { delay(100); applyVideoLimit() }
    LaunchedEffect(audioLimitText) { delay(100); applyAudioLimit() }
    LaunchedEffect(imageTempText) { delay(100); applyImageTemp() }
    LaunchedEffect(mediaTotalText) { delay(100); applyMediaTotal() }
    LaunchedEffect(suggestText) { delay(100); applySuggest() }
    LaunchedEffect(absoluteText) { delay(100); applyAbsolute() }
    LaunchedEffect(reserveText) { delay(100); applyReserve() }
    LaunchedEffect(refreshText) { delay(100); applyRefresh() }
    LaunchedEffect(longText, shortText, qualityText) { delay(100); applyImageSize() }
    LaunchedEffect(smallText, largeText, hugeText, headText, tailText) { delay(100); applyRouter() }

    fun requestLeave() {
        flushFields()
        onBack()
    }

    // 返回键：子页先回索引，索引才交给外面（出去前先把没落下的写完）。
    BackHandler(enabled = true) {
        if (section != null) {
            section = null
        } else {
            requestLeave()
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BackButton(onBack = { requestLeave() })
                Text(
                    text = section?.title ?: "应用设置",
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            }

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                if (section == null) {
                    SettingsIndex(onPick = { picked -> section = picked })
                } else {
                if (section == SettingsSection.Ui) {
                SettingsCard(modifier = Modifier.padding(top = 8.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "界面刷新周期（毫秒）",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        SettingField(
                            value = refreshText,
                            onChange = { refreshText = it },
                            placeholder = AppSettings.DEFAULT_UI_REFRESH.toString(),
                            modifier = Modifier.padding(top = 10.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复默认", selected = false) {
                                AppSettings.setUiRefreshMs(context, AppSettings.DEFAULT_UI_REFRESH)
                                refreshText = AppSettings.uiRefreshMs(context).toString()
                                notice = "刷新周期恢复成 ${AppSettings.DEFAULT_UI_REFRESH} ms"
                            }
                        }
                    }
                }
                }

                if (section == SettingsSection.Generation) {
                SettingsCard(modifier = Modifier.padding(top = 8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "允许生成新版本",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        SettingChip("开", selected = allowNewVersion) {
                            allowNewVersion = true
                            AppSettings.setAllowNewVersion(context, true)
                            notice = "重试会留下新版本"
                        }
                        Spacer(Modifier.width(6.dp))
                        SettingChip("关", selected = !allowNewVersion) {
                            allowNewVersion = false
                            AppSettings.setAllowNewVersion(context, false)
                            notice = "重试会覆盖当前这一版"
                        }
                    }
                }
                }

                if (section == SettingsSection.Generation) {
                    RetrySettingsCards(context = context) { notice = it }
                }

                if (section == SettingsSection.Generation) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "重试旧消息",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        SettingChip("只换这一条", selected = regenOld == AppSettings.REGEN_OLD_IN_PLACE) {
                            regenOld = AppSettings.REGEN_OLD_IN_PLACE
                            AppSettings.setRegenOldMessage(context, AppSettings.REGEN_OLD_IN_PLACE)
                            notice = "重试旧消息只换那一条，后面的不动"
                        }
                        Spacer(Modifier.width(6.dp))
                        SettingChip("删掉后面的", selected = regenOld == AppSettings.REGEN_OLD_TRUNCATE) {
                            regenOld = AppSettings.REGEN_OLD_TRUNCATE
                            AppSettings.setRegenOldMessage(context, AppSettings.REGEN_OLD_TRUNCATE)
                            notice = "重试旧消息会先问一句：后面几条会没掉"
                        }
                    }
                }
                }

                if (section == SettingsSection.Context) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenTokenizers)
                            .padding(start = 14.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "tokenizer 词表",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "按模型家族各用一份词表；没命中就用内置那份",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    RowDivider(leading = 14.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onOpenSkills)
                            .padding(start = 14.dp, end = 12.dp, top = 14.dp, bottom = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "技能",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "哪些技能要主动告诉模型；全文由它自己按需读取",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = "›",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "默认上下文窗口",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        SettingField(
                            value = windowText,
                            onChange = { windowText = it },
                            placeholder = AppSettings.DEFAULT_WINDOW.toString(),
                            modifier = Modifier.padding(top = 10.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复 ${AppSettings.DEFAULT_WINDOW}", selected = false) {
                                AppSettings.setDefaultContextWindow(context, AppSettings.DEFAULT_WINDOW)
                                windowText = AppSettings.DEFAULT_WINDOW.toString()
                                notice = "默认窗口恢复成 ${AppSettings.DEFAULT_WINDOW}"
                            }
                        }
                    }
                }
                }

                // —— 工具轮数（D244）——
                if (section == SettingsSection.Generation) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "工具轮数上限（0 = 不限制）",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        SettingField(
                            value = roundsText,
                            onChange = { roundsText = it },
                            placeholder = AppSettings.DEFAULT_MAX_ROUNDS.toString(),
                            modifier = Modifier.padding(top = 10.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复不限制", selected = false) {
                                AppSettings.setMaxRounds(context, AppSettings.DEFAULT_MAX_ROUNDS)
                                roundsText = AppSettings.DEFAULT_MAX_ROUNDS.toString()
                                notice = "工具轮数上限恢复成不限制"
                            }
                        }
                    }
                }
                }

                // —— 技能描述长度（D554）——
                //
                // 这一项是"技能块进上下文时每条描述最多几个字"。默认 0 = 不截断：
                // 现在的技能描述常常把"什么时候用"写在后面，截断正好切在那一句之前，
                // 模型于是不知道这个技能管什么——表现是"装了但没生效"。
                // 代价是不截断时这一块会变长，所以给一个可填的数，而不是写死。
                if (section == SettingsSection.Generation) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "技能描述截断（0 = 不截断）",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "技能块里每条描述最多保留几个字。0 = 原文全带——" +
                                "描述里的「什么时候该用」常常在最后一句，截掉之后模型就不知道它管什么。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        SettingField(
                            value = skillCharsText,
                            onChange = { skillCharsText = it },
                            placeholder = AppSettings.DEFAULT_SKILL_DESCRIPTION_CHARS.toString(),
                            modifier = Modifier.padding(top = 10.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复不截断", selected = false) {
                                AppSettings.setSkillDescriptionChars(
                                    context,
                                    AppSettings.DEFAULT_SKILL_DESCRIPTION_CHARS,
                                )
                                skillCharsText = AppSettings.DEFAULT_SKILL_DESCRIPTION_CHARS.toString()
                                notice = "技能描述恢复成不截断"
                            }
                        }
                    }
                }
                }

                // —— 导入体积上限（D567）——
                //
                // 三条导入/下载路径（Kelivo 导入、附件解包、声库下载）以前都没有上限：
                // 一个高压缩比的包或者一个不报长度的下载就能把分区写满。
                // 默认 0 = 不限制——这一项防的是"来路不明的包"，正常用户导入自己的备份
                // 不该先被一个数字拦住；填了之后超限会中止并说清超了多少，不静默截断。
                if (section == SettingsSection.Generation) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "导入体积上限（0 = 不限制）",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "单位 MB。管三处：导入备份时的包本身、解出来的数据库与附件、" +
                                "以及声库下载。超限会中止并删掉写了一半的文件——不会截断成" +
                                "一个看起来成功、实际少一半的备份。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        SettingField(
                            value = importLimitText,
                            onChange = { importLimitText = it },
                            placeholder = AppSettings.DEFAULT_IMPORT_LIMIT_MB.toString(),
                            modifier = Modifier.padding(top = 10.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复不限制", selected = false) {
                                AppSettings.setImportLimitMb(
                                    context,
                                    AppSettings.DEFAULT_IMPORT_LIMIT_MB,
                                )
                                importLimitText = AppSettings.DEFAULT_IMPORT_LIMIT_MB.toString()
                                notice = "导入体积恢复成不限制"
                            }
                        }
                    }
                }
                }

                // —— 上下文图片上限（D248）——
                if (section == SettingsSection.Images) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "多媒体上下文最多带几个",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "三类各算各的：图片满了不会把视频挤出去。" +
                                "一帧图几百 token，10 秒视频就是几千——所以视频那个数小得多。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        LimitRow(
                            label = "图片",
                            value = imageLimitText,
                            onChange = { imageLimitText = it },
                            fallback = AppSettings.DEFAULT_IMAGE_LIMIT,
                            max = AppSettings.MAX_IMAGE_LIMIT,
                            onReset = {
                                AppSettings.setImageLimit(context, AppSettings.DEFAULT_IMAGE_LIMIT)
                                imageLimitText = AppSettings.DEFAULT_IMAGE_LIMIT.toString()
                                notice = "图片上限恢复成 ${AppSettings.DEFAULT_IMAGE_LIMIT} 份"
                            },
                        )
                        LimitRow(
                            label = "视频",
                            value = videoLimitText,
                            onChange = { videoLimitText = it },
                            fallback = AppSettings.DEFAULT_VIDEO_LIMIT,
                            max = AppSettings.MAX_IMAGE_LIMIT,
                            onReset = {
                                AppSettings.setVideoLimit(context, AppSettings.DEFAULT_VIDEO_LIMIT)
                                videoLimitText = AppSettings.DEFAULT_VIDEO_LIMIT.toString()
                                notice = "视频上限恢复成 ${AppSettings.DEFAULT_VIDEO_LIMIT} 份"
                            },
                        )
                        LimitRow(
                            label = "音频",
                            value = audioLimitText,
                            onChange = { audioLimitText = it },
                            fallback = AppSettings.DEFAULT_AUDIO_LIMIT,
                            max = AppSettings.MAX_IMAGE_LIMIT,
                            onReset = {
                                AppSettings.setAudioLimit(context, AppSettings.DEFAULT_AUDIO_LIMIT)
                                audioLimitText = AppSettings.DEFAULT_AUDIO_LIMIT.toString()
                                notice = "音频上限恢复成 ${AppSettings.DEFAULT_AUDIO_LIMIT} 份"
                            },
                        )

                        // —— 临时多留几张（D272）——
                        // 和上面那个数是同一件事的两半，所以放在同一张卡里：
                        // 一个说"正常带几张"，一个说"满了还能多留几张"。
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(top = 14.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "满了还能临时多留几个",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        SettingField(
                            value = imageTempText,
                            onChange = { imageTempText = it },
                            placeholder = AppSettings.DEFAULT_IMAGE_TEMP.toString(),
                            modifier = Modifier.padding(top = 10.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复默认", selected = false) {
                                AppSettings.setImageTempLimit(context, AppSettings.DEFAULT_IMAGE_TEMP)
                                imageTempText = AppSettings.DEFAULT_IMAGE_TEMP.toString()
                                notice = "临时额度恢复成 ${AppSettings.DEFAULT_IMAGE_TEMP} 个"
                            }
                        }
                        // —— 总占用上限（D652）——
                        Text(
                            text = "多媒体上下文总占用上限（MB）",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(top = 14.dp),
                        )
                        Text(
                            text = "0 = 不限制。超限时这一轮照常全量发，下一次发消息前才把最旧的移出上下文" +
                                "（消息里的图与文件还在，只是不再进上下文）。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        SettingField(
                            value = mediaTotalText,
                            onChange = { mediaTotalText = it },
                            placeholder = AppSettings.DEFAULT_MEDIA_TOTAL_MB.toString(),
                            modifier = Modifier.padding(top = 10.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复默认", selected = false) {
                                AppSettings.setMediaTotalMb(context, AppSettings.DEFAULT_MEDIA_TOTAL_MB)
                                mediaTotalText = AppSettings.DEFAULT_MEDIA_TOTAL_MB.toString()
                                notice = "多媒体总占用恢复成不限制"
                            }
                        }
                    }
                }
                }

                // —— 压缩（D274）——
                if (section == SettingsSection.Context) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "压缩的两条线",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Row(modifier = Modifier.padding(top = 10.dp)) {
                            SettingField(
                                value = suggestText,
                                onChange = { suggestText = it },
                                placeholder = percentText(AppSettings.DEFAULT_SUGGEST),
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            SettingField(
                                value = absoluteText,
                                onChange = { absoluteText = it },
                                placeholder = percentText(AppSettings.DEFAULT_ABSOLUTE),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Text(
                            text = "左：建议线（默认 ${percentText(AppSettings.DEFAULT_SUGGEST)}）　" +
                                "右：绝对线（默认 ${percentText(AppSettings.DEFAULT_ABSOLUTE)}）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复默认", selected = false) {
                                AppSettings.setSuggestLine(context, AppSettings.DEFAULT_SUGGEST)
                                AppSettings.setAbsoluteLine(context, AppSettings.DEFAULT_ABSOLUTE)
                                suggestText = percentText(AppSettings.suggestLine(context))
                                absoluteText = percentText(AppSettings.absoluteLine(context))
                                notice = "两条线恢复成默认"
                            }
                        }

                        // 到了绝对线要不要自己压一次（D326）。标题本身说清语义，
                        // 不再补小字——"只在轮末、只认绝对线"是这一行的全部意思。
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "到了绝对线自动压一次",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = autoCompress,
                                onCheckedChange = { on ->
                                    autoCompress = on
                                    AppSettings.setAutoCompress(context, on)
                                },
                            )
                        }

                        // 每条用户消息末尾带发送时间（D642）：只改发出去的那一份，
                        // 库里的正文不动；时间落在消息末尾，不影响前缀缓存。
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "每条用户消息末尾带上发送时间",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = appendSendTime,
                                onCheckedChange = { on ->
                                    appendSendTime = on
                                    AppSettings.setAppendSendTime(context, on)
                                },
                            )
                        }

                        // 阻塞无关会话文件（D652）：跨会话工具只碰本会话与子 AGENT 的会话。
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "阻塞当前会话访问无关会话的文件",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "开着时跨会话工具只能访问本会话与本助手子 AGENT 的会话；" +
                                        "关掉之后任意会话 id 都放行。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                            Switch(
                                checked = blockUnrelated,
                                onCheckedChange = { on ->
                                    blockUnrelated = on
                                    AppSettings.setBlockUnrelatedSessions(context, on)
                                },
                            )
                        }

                        // —— 给输出留（D274）——
                        Text(
                            text = "给输出留多少 token",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(top = 14.dp),
                        )
                        SettingField(
                            value = reserveText,
                            onChange = { reserveText = it },
                            placeholder = AppSettings.DEFAULT_RESERVE.toString(),
                            modifier = Modifier.padding(top = 10.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复默认", selected = false) {
                                AppSettings.setReserveOutput(context, AppSettings.DEFAULT_RESERVE)
                                reserveText = AppSettings.DEFAULT_RESERVE.toString()
                                notice = "输出预留恢复成按模型算"
                            }
                        }
                    }
                }
                }

                // —— 上下文档位（D275）——
                if (section == SettingsSection.Context) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "上下文管理档位",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "模式一 全量保留 / 模式二 规则路由 / 模式三 模型打标 / 模式四 灰烬模式",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(modifier = Modifier.padding(top = 10.dp)) {
                            listOf(
                                "full" to "一 全量",
                                "rule" to "二 规则",
                                "mark" to "三 打标",
                                "ash" to "四 灰烬",
                            ).forEachIndexed { index, (mode, label) ->
                                if (index > 0) Spacer(Modifier.width(8.dp))
                                SettingChip(label = label, selected = contextMode == mode) {
                                    AppSettings.setContextMode(context, mode)
                                    contextMode = AppSettings.contextMode(context)
                                    notice = when (mode) {
                                        "full" -> "模式一：什么都不做，与普通 AI 客户端一样"
                                        "rule" -> "模式二：规则路由，大的工具结果按规则换形态"
                                        "mark" -> "模式三：模型打标，策略层执行"
                                        else -> "模式四：灰烬模式，模型有完全编辑权"
                                    }
                                }
                            }
                        }

                        // 内容形态阈值：模式一时用不上，但值留着（切回模式二还是上次那份）。
                        Text(
                            text = "内容形态阈值（token）",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(top = 14.dp),
                        )
                        Text(
                            text = "小 / 大 / 超大 必须递增；头 / 尾 是截断时各留多少",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingField(
                                value = smallText,
                                onChange = { smallText = it },
                                placeholder = AppSettings.DEFAULT_ROUTER_SMALL.toString(),
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            SettingField(
                                value = largeText,
                                onChange = { largeText = it },
                                placeholder = AppSettings.DEFAULT_ROUTER_LARGE.toString(),
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            SettingField(
                                value = hugeText,
                                onChange = { hugeText = it },
                                placeholder = AppSettings.DEFAULT_ROUTER_HUGE.toString(),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingField(
                                value = headText,
                                onChange = { headText = it },
                                placeholder = AppSettings.DEFAULT_ROUTER_HEAD.toString(),
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            SettingField(
                                value = tailText,
                                onChange = { tailText = it },
                                placeholder = AppSettings.DEFAULT_ROUTER_TAIL.toString(),
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.weight(1f))
                        }
                        Text(
                            text = "左：小 / 大 / 超大　右：头 / 尾（默认 " +
                                "${AppSettings.DEFAULT_ROUTER_SMALL} / ${AppSettings.DEFAULT_ROUTER_LARGE} / " +
                                "${AppSettings.DEFAULT_ROUTER_HUGE}，头尾 ${AppSettings.DEFAULT_ROUTER_HEAD}）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        Row(modifier = Modifier.padding(top = 8.dp)) {
                            SettingChip("恢复默认", selected = false) {
                                AppSettings.setRouterValue(context, "context.router.small", AppSettings.DEFAULT_ROUTER_SMALL)
                                AppSettings.setRouterValue(context, "context.router.large", AppSettings.DEFAULT_ROUTER_LARGE)
                                AppSettings.setRouterValue(context, "context.router.huge", AppSettings.DEFAULT_ROUTER_HUGE)
                                AppSettings.setRouterValue(context, "context.router.head", AppSettings.DEFAULT_ROUTER_HEAD)
                                AppSettings.setRouterValue(context, "context.router.tail", AppSettings.DEFAULT_ROUTER_TAIL)
                                smallText = AppSettings.DEFAULT_ROUTER_SMALL.toString()
                                largeText = AppSettings.DEFAULT_ROUTER_LARGE.toString()
                                hugeText = AppSettings.DEFAULT_ROUTER_HUGE.toString()
                                headText = AppSettings.DEFAULT_ROUTER_HEAD.toString()
                                tailText = AppSettings.DEFAULT_ROUTER_TAIL.toString()
                                notice = "内容形态阈值恢复默认"
                            }
                        }
                    }
                }
                }

                // —— 图片模式（D270）——
                if (section == SettingsSection.Images) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Text(
                            text = "用户发的图怎么进请求",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "直发：图直接发给模型，省一次工具往返，但每张都占上下文。" +
                                "路径信息：只把文件名告诉它，要看哪张由它自己调「查看媒体」挑。" +
                                "路径信息只在会话绑了工作区时生效——没绑的话它调不动「查看媒体」，" +
                                "图就白给了，那种情况会自动退回直发。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                        Row(modifier = Modifier.padding(top = 10.dp)) {
                            SettingChip(
                                label = "直发",
                                selected = imageMode == AppSettings.IMAGE_MODE_INLINE,
                            ) {
                                AppSettings.setImageMode(context, AppSettings.IMAGE_MODE_INLINE)
                                imageMode = AppSettings.imageMode(context)
                                notice = "图片改成直发：图直接发给模型"
                            }
                            Spacer(Modifier.width(8.dp))
                            SettingChip(
                                label = "路径信息",
                                selected = imageMode == AppSettings.IMAGE_MODE_PATH,
                            ) {
                                AppSettings.setImageMode(context, AppSettings.IMAGE_MODE_PATH)
                                imageMode = AppSettings.imageMode(context)
                                notice = "图片改成路径信息：只给文件名，让它自己挑"
                            }
                        }
                    }
                }
                }

                // —— 图片压缩（D241）——
                if (section == SettingsSection.Images) {
                SettingsCard(modifier = Modifier.padding(top = 10.dp)) {
                    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "发图前压缩",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "选图那一刻就压：按长边/短边等比缩，再按质量重编码。" +
                                        if (compress) "" else "现在是关的：原图直发。",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            SettingChip("开", selected = compress) {
                                compress = true
                                AppSettings.setImageCompress(context, true)
                                notice = "发图前会压缩"
                            }
                            Spacer(Modifier.width(6.dp))
                            SettingChip("关", selected = !compress) {
                                compress = false
                                AppSettings.setImageCompress(context, false)
                                notice = "原图直发（大图会很慢，也占地方）"
                            }
                        }
                        Row(modifier = Modifier.padding(top = 10.dp)) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "长边像素",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                SettingField(
                                    value = longText,
                                    onChange = { longText = it },
                                    placeholder = AppSettings.DEFAULT_IMAGE_LONG.toString(),
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "短边像素",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                SettingField(
                                    value = shortText,
                                    onChange = { shortText = it },
                                    placeholder = AppSettings.DEFAULT_IMAGE_SHORT.toString(),
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "质量 %",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                SettingField(
                                    value = qualityText,
                                    onChange = { qualityText = it },
                                    placeholder = AppSettings.DEFAULT_IMAGE_QUALITY.toString(),
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            }
                        }
                        Row(modifier = Modifier.padding(top = 10.dp)) {
                            SettingChip("恢复默认", selected = false) {
                                AppSettings.setImageLongEdge(context, AppSettings.DEFAULT_IMAGE_LONG)
                                AppSettings.setImageShortEdge(context, AppSettings.DEFAULT_IMAGE_SHORT)
                                AppSettings.setImageQuality(context, AppSettings.DEFAULT_IMAGE_QUALITY)
                                longText = AppSettings.DEFAULT_IMAGE_LONG.toString()
                                shortText = AppSettings.DEFAULT_IMAGE_SHORT.toString()
                                qualityText = AppSettings.DEFAULT_IMAGE_QUALITY.toString()
                                notice = "恢复成 2048 / 2048 / 90%"
                            }
                        }
                    }
                }
                }

                } // section != null

                notice?.let { line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                    )
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

/** 应用设置的索引页：四行入口，一行一件事，行高 52，没有小字。 */
@Composable
private fun SettingsIndex(onPick: (SettingsSection) -> Unit) {
    SettingsCard(modifier = Modifier.padding(top = 8.dp)) {
        SettingsSection.entries.forEachIndexed { index, section ->
            if (index > 0) RowDivider(leading = 14.dp)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .clickable { onPick(section) }
                    .padding(start = 14.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
            ) {
                Text(
                    text = section.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    imageVector = ActionIcons.ChevronRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

/**
 * 一行上限：标签 + 输入框 + 「默认 N」。
 *
 * 三类各占一行而不是一行三格：屏幕上那条窄，三格挤在一起时分不清哪个数属于哪一类——
 * 而这三个数**本来就可以不一样**，摆错一列就是错的。
 */
@Composable
private fun LimitRow(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    fallback: Int,
    max: Int,
    onReset: () -> Unit,
) {
    Column(modifier = Modifier.padding(top = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.width(44.dp),
            )
            Box(modifier = Modifier.weight(1f)) {
                SettingField(
                    value = value,
                    onChange = onChange,
                    placeholder = fallback.toString(),
                )
            }
            Spacer(Modifier.width(8.dp))
            SettingChip("默认 $fallback", selected = false) { onReset() }
        }
        val parsed = value.trim().toIntOrNull()
        if (parsed != null && parsed !in 1..max) {
            Text(
                text = "只能填 1–$max（端点每请求最多 $max 份）",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = 44.dp, top = 2.dp),
            )
        }
    }
}

/**
 * 这一页自己的输入框。`ProviderField` 是 ProviderScreens 的文件私有件，跨文件用不了。
 *
 * 与项目里其它输入框同形：填色小框、没有下划线、空值时显示占位。
 */
@Composable
internal fun SettingField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    /** 密码这类：掩码显示。 */
    secret: Boolean = false,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            BasicTextField(
                value = value,
                onValueChange = onChange,
                singleLine = true,
                visualTransformation = if (secret) {
                    androidx.compose.ui.text.input.PasswordVisualTransformation()
                } else {
                    androidx.compose.ui.text.input.VisualTransformation.None
                },
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth(),
            )
            if (value.isBlank()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** 这一页自己的分组卡。`GroupCard` 是 ProviderScreens 的文件私有件，跨文件用不了。 */
@Composable
internal fun SettingsCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp),
    ) {
        Column(modifier = Modifier.padding(vertical = 4.dp)) { content() }
    }
}

/** 行内小胶囊：这一页的两个动作都同形（ui-taste：控件用行内 chip，不用 Material Switch）。 */
@Composable
internal fun SettingChip(
    label: String,
    selected: Boolean,
    /** 灰的那一档：**点不动**。名字里要写清缺什么（见 MCP 的「容器（未安装）」）。 */
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        modifier = if (enabled) Modifier.clickable(onClick = onClick) else Modifier,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = when {
                selected -> MaterialTheme.colorScheme.onPrimary
                enabled -> MaterialTheme.colorScheme.onSurface
                else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
            },
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

/** 0.75 → "75"：界面上是百分数，存的是 0–1。 */
internal fun percentText(value: Double): String = (value * 100).roundToInt().toString()

/** "75" → 75.0；带小数也认（"72.5"）。填不成数就返回 null，由调用方说清哪里不对。 */
internal fun parsePercent(raw: String): Double? =
    raw.trim().removeSuffix("%").trim().toDoubleOrNull()?.takeIf { it.isFinite() }

/** 阈值那一格读出来（没存过就用默认值）。 */
private fun routerText(context: Context, key: String, fallback: Int): String =
    AppSettings.routerValue(context, key, fallback).toString()

