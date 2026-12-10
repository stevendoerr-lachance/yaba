package dev.steven.s3control.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper

/** The activity this context belongs to, through any wrappers (themes, locale overrides), or null. */
internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
