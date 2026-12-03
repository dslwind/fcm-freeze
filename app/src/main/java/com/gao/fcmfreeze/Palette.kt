package com.gao.fcmfreeze

import android.content.Context
import android.content.res.Configuration

/** 与 fcm-keeper 的 Palette.kt 同一套：状态色固定，表面/文字色随深浅色模式切换。 */
class Palette private constructor(ctx: Context) {
    private val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES

    val page = if (dark) 0xFF111110.toInt() else 0xFFF3F2EF.toInt()
    val surface = if (dark) 0xFF1A1A19.toInt() else 0xFFFCFCFB.toInt()
    val surfaceAlt = if (dark) 0xFF232322.toInt() else 0xFFEEEde9.toInt()
    val textPrimary = if (dark) 0xFFF0EFEC.toInt() else 0xFF0B0B0B.toInt()
    val textSecondary = if (dark) 0xFFC3C2B7.toInt() else 0xFF52514E.toInt()
    val neutral = if (dark) 0xFF383835.toInt() else 0xFFE4E3DF.toInt()
    val series = if (dark) 0xFF3987E5.toInt() else 0xFF2A78D6.toInt()

    val good = 0xFF0CA30C.toInt()
    val warning = 0xFFFAB219.toInt()
    val critical = 0xFFD03B3B.toInt()

    fun level(l: Int) = when (l) {
        0 -> good
        1 -> warning
        else -> critical
    }

    companion object {
        @Volatile
        private var cached: Palette? = null

        fun of(ctx: Context): Palette =
            cached ?: synchronized(this) { cached ?: Palette(ctx.applicationContext).also { cached = it } }
    }
}
