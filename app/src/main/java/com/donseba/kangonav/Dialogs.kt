package com.donseba.kangonav

import android.app.Activity
import android.app.AlertDialog

/** Alert dialogs in the screen's own light or dark. */
fun dialogTheme(night: Boolean) = if (night) {
    android.R.style.Theme_Material_Dialog_Alert
} else {
    android.R.style.Theme_Material_Light_Dialog_Alert
}

/** A yes/no question before something that can't be undone with one tap (e.g. stopping a trip). */
fun confirmDialog(
    activity: Activity,
    night: Boolean,
    title: Int,
    message: Int,
    confirm: Int,
    dismiss: Int,
    onConfirm: () -> Unit,
): AlertDialog = AlertDialog.Builder(activity, dialogTheme(night))
    .setTitle(title)
    .setMessage(message)
    .setPositiveButton(confirm) { _, _ -> onConfirm() }
    .setNegativeButton(dismiss, null)
    .create()
