package com.hesier.lumy.ui.login

import android.content.Context
import android.text.TextUtils.htmlEncode
import com.hesier.lumy.R
import com.hesier.lumy.core.ServerKind
import com.hesier.lumy.net.PhoneInputServer
import com.hesier.lumy.ui.label

/** Self-contained page: no remote scripts, fonts, analytics or storage. */
internal fun phoneInputPage(context: Context, kind: ServerKind): String {
    fun text(id: Int) = htmlEncode(context.getString(id))
    val title = htmlEncode(context.getString(R.string.direct_login_title, kind.label(context)))
    val addressHint = if (kind == ServerKind.FNOS) R.string.direct_login_fnos_hint else R.string.direct_login_hint
    val addressExample = if (kind == ServerKind.FNOS) R.string.direct_login_fnos_address_hint else R.string.direct_login_address_hint
    val fields = """
        <label for="address">${text(R.string.direct_login_address)}</label>
        <input id="address" name="address" required maxlength="2048" aria-describedby="address-help" inputmode="url" autocapitalize="none" spellcheck="false" placeholder="${text(addressExample)}">
        <p id="address-help" class="help">${text(addressHint)}</p>
        <label for="username">${text(R.string.direct_login_username)}</label>
        <input id="username" name="username" required maxlength="256" autocapitalize="none" spellcheck="false">
        <label for="password">${text(R.string.direct_login_password)}</label>
        <input id="password" name="password" type="password" maxlength="4096" autocomplete="new-password">
        <label for="name">${text(R.string.direct_login_name)}</label>
        <input id="name" name="name" maxlength="128">
        <label for="proxy-mode">${text(R.string.server_proxy_title)}</label>
        <select id="proxy-mode" name="proxy_mode">
          <option value="">${text(R.string.phone_input_proxy_keep)}</option>
          <option value="off">${text(R.string.off)}</option>
          <option value="HTTP">${text(R.string.proxy_protocol_http)}</option>
          <option value="HTTPS">${text(R.string.proxy_protocol_https)}</option>
          <option value="SOCKS5">${text(R.string.proxy_protocol_socks)}</option>
        </select>
        <fieldset id="proxy-fields" hidden disabled>
          <label for="proxy-host">${text(R.string.proxy_host)}</label>
          <input id="proxy-host" name="proxy_host" required maxlength="253" inputmode="url" autocapitalize="none" spellcheck="false">
          <label for="proxy-port">${text(R.string.proxy_port)}</label>
          <input id="proxy-port" name="proxy_port" required type="number" min="1" max="65535" inputmode="numeric">
          <label class="checkbox"><input id="proxy-auth" name="proxy_auth" type="checkbox">${text(R.string.proxy_auth)}</label>
          <fieldset id="proxy-login" hidden disabled>
            <label for="proxy-username">${text(R.string.proxy_username)}</label>
            <input id="proxy-username" name="proxy_username" required maxlength="256" autocapitalize="none" spellcheck="false">
            <label for="proxy-password">${text(R.string.proxy_password)}</label>
            <input id="proxy-password" name="proxy_password" required type="password" maxlength="4096" autocomplete="new-password">
          </fieldset>
        </fieldset>
    """.trimIndent()
    val script = """
        const proxyMode=document.getElementById('proxy-mode'),proxyFields=document.getElementById('proxy-fields');
        const proxyAuth=document.getElementById('proxy-auth'),proxyLogin=document.getElementById('proxy-login');
        function updateProxyFields(){
          const enabled=proxyMode.value!==''&&proxyMode.value!=='off';
          proxyFields.hidden=proxyFields.disabled=!enabled;
          proxyLogin.hidden=proxyLogin.disabled=!enabled||!proxyAuth.checked;
        }
        proxyMode.addEventListener('change',updateProxyFields);
        proxyAuth.addEventListener('change',updateProxyFields);
        updateProxyFields();
    """.trimIndent()
    return phonePage(
        title, fields, script,
        eyebrow = text(R.string.phone_input_title),
        hint = text(R.string.phone_input_web_hint),
        submit = text(R.string.phone_input_send),
        success = text(R.string.phone_input_sent),
        failure = text(R.string.phone_input_web_error),
    )
}

internal fun phoneSearchPage(context: Context): String {
    fun text(id: Int) = htmlEncode(context.getString(id))
    val fields = """
        <label for="query">${text(R.string.search_hint)}</label>
        <input id="query" name="query" type="search" required autofocus maxlength="${PhoneInputServer.MAX_QUERY_LENGTH}">
    """.trimIndent()
    return phonePage(
        text(R.string.nav_search), fields, script = "",
        eyebrow = text(R.string.phone_input_title),
        hint = text(R.string.phone_search_hint),
        submit = text(R.string.nav_search),
        success = text(R.string.phone_search_sent),
        failure = text(R.string.phone_search_error),
    )
}

private fun phonePage(
    title: String, fields: String, script: String, eyebrow: String, hint: String,
    submit: String, success: String, failure: String,
): String {
    return """
        <!doctype html><html><head><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>$title · Lumy</title>
        <style>
        *{box-sizing:border-box}body{font:17px system-ui,sans-serif;background:#1c1917;color:#fafaf9;margin:0;padding:24px}
        main{max-width:480px;margin:auto}h1{font-size:26px;margin:8px 0}p{line-height:1.6;color:#d6d3d1}
        .eyebrow{font-size:14px;color:#fbbf24;margin:0}.help{font-size:14px;margin:8px 0 0}
        label{display:block;margin:20px 0 6px}input,select,button{width:100%;font:inherit;border-radius:10px;padding:14px}
        input,select{background:#292524;color:#fafaf9;border:1px solid #78716c}button{margin-top:24px;border:0;background:#fbbf24;color:#1c1917}
        fieldset{border:0;margin:0;padding:0;min-width:0}
        .checkbox{display:flex;align-items:center;gap:10px}
        .checkbox input{width:20px;height:20px;margin:0;accent-color:#fbbf24}
        button:disabled{opacity:.5}:focus-visible{outline:3px solid #fbbf24}#status{white-space:pre-wrap}
        </style></head><body><main><p class="eyebrow">Lumy · $eyebrow</p><h1>$title</h1>
        <p>$hint</p><form id="form" autocomplete="off">
        $fields
        <button id="send" type="submit">$submit</button></form>
        <p id="status" role="status" aria-live="polite"></p>
        <template id="success">$success</template>
        <template id="failure">$failure</template>
        <script>
        const token=location.hash.slice(1),form=document.getElementById('form'),send=document.getElementById('send'),status=document.getElementById('status');
        $script
        if(!token){send.disabled=true;status.textContent=document.getElementById('failure').content.textContent;}
        form.addEventListener('submit',async event=>{
          event.preventDefault();send.disabled=true;status.textContent='';
          try{
            const body=new URLSearchParams(new FormData(form));
            const response=await fetch('/submit',{method:'POST',headers:{'X-Lumy-Token':token},body,credentials:'omit',cache:'no-store'});
            if(!response.ok)throw new Error();
            form.reset();form.hidden=true;status.textContent=document.getElementById('success').content.textContent;
          }catch(error){status.textContent=document.getElementById('failure').content.textContent;send.disabled=false;}
        });
        </script></main></body></html>
    """.trimIndent()
}
