package com.nmoi.agent.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp

/**
 * 「我」这一份身份（D515）：名字与头像。
 *
 * 从前这两样都是写死的：`private const val USER_NAME = "我"`，头像一直是首字圆标，
 * 抽屉里点下去只弹一句"待接"（D140 说要先有头像存储）。
 *
 * # 为什么存在偏好里，而不是库里
 *
 * 跟 `AppSettings` 里那些一样：这是"这台设备上的我长什么样"，跟会话无关，
 * 也不该跟着库导出跑到别人机器上。规整与命名的规距在 [ProfileRules]（那一半能单测）。
 *
 * # 为什么留一份在内存里
 *
 * 抽屉那一行、聊天页每条用户消息的抬头、分享出去的 Markdown 标题，三处都要它。
 * 每处各读一次偏好的话，改完名字要等重启才一致；这里存成 Compose 状态，
 * 改完那一处一变，三处跟着变。
 */
internal object UserProfile {

    /** 没设过、或者清空之后的名字（真正那一份在 [ProfileRules.NAME_DEFAULT]）。 */
    const val DEFAULT_NAME = ProfileRules.NAME_DEFAULT

    /** 名字最多几个字（真正那一份在 [ProfileRules.NAME_MAX]）。 */
    const val MAX_NAME = ProfileRules.NAME_MAX

    private const val FILE = "nmoi_user"
    private const val KEY_NAME = "name"
    private const val KEY_AVATAR = "avatar"

    private var loaded = false

    private var storedName by mutableStateOf(ProfileRules.NAME_DEFAULT)
    private var storedAvatar by mutableStateOf<String?>(null)

    /**
     * 当前名字。空白 / 未设置都读作 [DEFAULT_NAME]——界面上没有"没有名字"这一档，
     * 分享出去那一段 Markdown 总得有个称呼。
     */
    fun name(context: Context): String {
        ensure(context)
        return storedName
    }

    /** 当前头像的文件名（`files/avatars/` 下那一个）。`null` = 没有头像。 */
    fun avatarFileName(context: Context): String? {
        ensure(context)
        return storedAvatar
    }

    /**
     * 改名。**清空 = 回到默认**，不是"没有名字"。
     *
     * 返回真正存下去的那个（被截到 12 个字、被合并空白之后的）——界面上那句"已改"
     * 要照着它念，不然用户手里写着一串、界面上是另一串。
     */
    fun rename(context: Context, text: String): String {
        ensure(context)
        val value = ProfileRules.cleanName(text)
        prefs(context).edit().putString(KEY_NAME, value).apply()
        storedName = value
        NLog.i("Profile", "名字改成「$value」")
        return value
    }

    fun setAvatarName(context: Context, file: String?) {
        ensure(context)
        val value = file?.takeIf { ProfileRules.isOurs(it) }
        prefs(context).edit().putString(KEY_AVATAR, value.orEmpty()).apply()
        storedAvatar = value
    }

    private fun ensure(context: Context) {
        if (loaded) return
        val preferences = prefs(context)
        storedName = ProfileRules.cleanName(preferences.getString(KEY_NAME, "").orEmpty())
        storedAvatar = preferences.getString(KEY_AVATAR, "").orEmpty()
            .takeIf { ProfileRules.isOurs(it) }
        loaded = true
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/**
 * "我"的圆标：有头像画头像，没有就画首字。
 *
 * 两处共用（抽屉顶上 40dp、每条用户消息抬头 32dp），所以放在这里而不是各自画一遍——
 * 各画一遍的下场是"抽屉里换了头像、聊天页还是那个'我'"。
 */
@Composable
internal fun UserAvatar(size: Dp) {
    val context = LocalContext.current
    // 读的是状态：换头像那一刻这一处就跟着重画，不用等重进页面。
    val name = UserProfile.avatarFileName(context)
    val bitmap: Bitmap? = remember(name) { AvatarStore.bitmap(context, name) }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = "我的头像",
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(CircleShape),
        )
    } else {
        InitialDisc(letter = UserProfile.name(context).take(1), size = size, mine = true)
    }
}

/**
 * 首字圆标。
 *
 * 它明确地不是一张脸，也不假装自己是谁——所以没头像时宁可用它，也不用一张通用人像。
 * 助手那一侧仍然用它（助手的头像字节还没有，`Assistant` 只有名字）。
 */
@Composable
internal fun InitialDisc(letter: String, size: Dp, mine: Boolean) {
    Surface(
        shape = CircleShape,
        color = if (mine) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        modifier = Modifier.size(size),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = letter.ifBlank { ProfileRules.NAME_DEFAULT },
                style = MaterialTheme.typography.labelLarge,
                color = if (mine) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 1,
            )
        }
    }
}