# Server on by push notification — setup (one time)

1. Firebase console → project `rasfocus-c746d` → Project settings → add an Android app, package `com.rasel.jsserver`. Note the **App ID** (`1:…:android:…`) and the **Sender ID**.
2. GitHub → JSServer → Settings → Secrets → new secret `FCM_JSON`:
   `{"appId":"1:…:android:…","projectId":"rasfocus-c746d","senderId":"…"}` — the next build includes push.
3. Firebase console → Project settings → Service accounts → Generate new private key (JSON).
4. Cloudflare (free) → Workers → new Worker with `worker.js`; Settings → Secrets: `FCM_SA` = that whole JSON.
5. Put the Worker URL in `ui.html` (`var PUSH_URL`) and `raseledutools.github.io/telephone/index.html`.
6. Install the new APK on the server phone and open it once (the phone then publishes its push address).
