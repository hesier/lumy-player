package com.hesier.lumy.ui.login

import android.content.Intent
import android.widget.Toast
import com.hesier.lumy.LumyApp
import com.hesier.lumy.R
import com.hesier.lumy.ServerNetwork
import com.hesier.lumy.data.ServerProxy
import com.hesier.lumy.ui.ThemedActivity
import java.util.UUID

/** Carries the pending policy across login screens without putting proxy credentials into an Intent. */
internal class ServerProxyDraft(val policy: ServerProxy, val network: ServerNetwork?) {
    val id: String = UUID.randomUUID().toString()

    fun attach(intent: Intent): Intent = intent.putExtra(EXTRA_ID, id)

    companion object {
        private const val EXTRA_ID = "server_proxy_draft"

        fun save(activity: ThemedActivity, policy: ServerProxy): ServerProxyDraft {
            val app = LumyApp.instance
            val draft = ServerProxyDraft(policy, app.createServerNetwork(policy))
            app.serverProxyDraft = draft
            draft.attach(activity.intent)
            return draft
        }

        fun network(draft: ServerProxyDraft?, replaceId: String?): ServerNetwork? =
            if (draft != null) draft.network else LumyApp.instance.serverNetwork(replaceId)

        fun transfer(from: Intent, to: Intent): Intent =
            from.getStringExtra(EXTRA_ID)?.let { to.putExtra(EXTRA_ID, it) } ?: to

        fun resolve(activity: ThemedActivity): ServerProxyDraft? {
            val id = activity.intent.getStringExtra(EXTRA_ID) ?: return null
            val draft = LumyApp.instance.serverProxyDraft
            if (draft?.id == id) return draft
            Toast.makeText(activity, R.string.server_proxy_draft_expired, Toast.LENGTH_LONG).show()
            activity.finish()
            return null
        }
    }
}
