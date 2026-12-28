package com.hesier.lumy.ui.widget

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.hesier.lumy.R
import com.hesier.lumy.databinding.ViewActionButtonBinding
import com.hesier.lumy.databinding.ViewBadgeBinding

fun ViewGroup.addActionButton(
    icon: Int,
    label: CharSequence,
    primary: Boolean = false,
    onClick: () -> Unit,
): View {
    val b = ViewActionButtonBinding.inflate(LayoutInflater.from(context), this, true)
    if (primary) b.root.setBackgroundResource(R.drawable.button_primary_bg)
    b.icon.setImageResource(icon)
    b.label.text = label
    b.root.setOnClickListener { onClick() }
    return b.root
}

fun ViewGroup.addBadge(text: String): TextView {
    val b = ViewBadgeBinding.inflate(LayoutInflater.from(context), this, true)
    b.root.text = text
    return b.root
}
