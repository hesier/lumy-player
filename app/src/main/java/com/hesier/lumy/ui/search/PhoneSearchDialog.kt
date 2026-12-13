package com.hesier.lumy.ui.search

import android.app.Dialog
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import androidx.fragment.app.FragmentActivity
import com.hesier.lumy.R
import com.hesier.lumy.databinding.ViewPhoneSearchBinding
import com.hesier.lumy.ui.login.PhoneInputPanel

internal class PhoneSearchDialog(activity: FragmentActivity, onQuery: (String) -> Unit) :
    Dialog(activity, R.style.Theme_Lumy_Panel) {
    private val panel = PhoneInputPanel.search(activity) { query ->
        if (isShowing) {
            dismiss()
            onQuery(query)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ViewPhoneSearchBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window?.apply {
            setLayout((480 * context.resources.displayMetrics.density).toInt(), WindowManager.LayoutParams.MATCH_PARENT)
            setGravity(Gravity.END)
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        binding.cancel.setOnClickListener { dismiss() }
        binding.phoneInput.refresh.setOnClickListener { panel.start(binding.phoneInput) }
        binding.phoneInput.refresh.requestFocus()
        panel.start(binding.phoneInput)
    }

    override fun onStop() {
        panel.close()
        super.onStop()
    }
}
