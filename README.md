# JS Server (APK)

ফোনে .js সার্ভার চালানোর অ্যাপ (nodejs-mobile, Node 18)। Termux লাগে না।

## বিল্ড ও অটো আপডেট
main-এ push করলে Actions সাইন করা APK বানিয়ে `v<N>` ট্যাগে Release করে (N = বিল্ড নম্বর = versionCode)। ইনস্টল করা অ্যাপ প্রতি ১৫ মিনিটে (অ্যাপ বন্ধ থাকলেও) নতুন ট্যাগ খোঁজে, নোটিফিকেশন দেয়, আর Wi-Fi তে নিজে ডাউনলোড করে ইনস্টল করে। রিলিজে `JSServer.apk` নামটাই থাকতে হবে। রিপো public থাকতে হবে।

## Telephone (chat server)
`app/src/main/assets/chat/`: `server.js` (ফাইল, Drive), `tel.js` (Telephone API), `ui.html` (screen)। `ui.html` আর `raseledutools.github.io/telephone/index.html` হুবহু একই ফাইল, একটা বদলালে অন্যটাতেও কপি করুন।
- লগইন: ফোন নম্বর + PIN (প্রথমবারের PIN-ই থাকে)।
- Drive যুক্ত থাকলে সব upload (ছবি ও status সহ) Drive-এ যায়, তারপর ফোন থেকে মোছে। ব্যর্থ হলে আবার চেষ্টা হয়। "Delete for everyone", status মোছা বা ২৪ ঘণ্টা পার হলে Drive থেকেও মোছে। ছবি ও status Drive-এ private থাকে, ফোনের server দিয়ে দেখায়; video/audio/file link দিয়ে সরাসরি Drive থেকে খোলে।
- ডাটা: `telephone.json` ও `uploads/`। কেউ PIN ভুলে গেলে ওই ফাইলের `users` থেকে তার নম্বর মুছতে হবে (সার্ভার বন্ধ রেখে)।
- মোবাইল ডাটায় call না লাগলে `server.js`-এর পাশে `turn.json` দিন: `[{"urls":["turn:..."],"username":"...","credential":"..."}]`
- APK আপডেটের পর সার্ভার একবার বন্ধ করে আবার চালু করুন।

## CC Camera
Telephone মেনু (⋮) থেকে:
- **সার্ভার ফোন**: "📷 এই ফোনকে CC Camera বানান" → পেছনের/সামনের ক্যামেরা বেছে নিন। `CameraService` (foreground, নোটিফিকেশনে "বন্ধ করুন") ক্যামেরার ছবি (JPEG, ~১৫ ফ্রেম/সেকেন্ড, একটানা stream) নিজের ফোনের chat সার্ভারে (`/tel/cam/push`, শুধু 127.0.0.1) পাঠায়। chat সার্ভার চালু থাকতে হবে। কেউ না দেখলে ফ্রেম প্রায় বন্ধ থাকে।
- **অন্য সব ফোন**: "📹 CC Camera (লাইভ দেখুন)" চাপলেই লাইভ ছবি (লগইন করা সবাই দেখতে পারে)।
- **দুই রকম শেয়ার** ("এই ফোনকে CC Camera বানান" চাপলে বেছে নিন): **WebRTC** (স্মুথ, HD ভিডিও, hardware encoder; অ্যাপে `io.github.webrtc-sdk:android` আছে) অথবা **JPEG** (আগের মতো, সব নেটওয়ার্কে চলে)। যে ফোনগুলো দেখছে তারা নিজে থেকেই ধরে নেয় কোনটা চলছে। WebRTC-তে ভিডিও সরাসরি ফোন থেকে দর্শকের কাছে যায়; সার্ভারে শুধু দুটো ছোট SDP বার্তা আসে-যায় (`/tel/cam/rtc`, `/tel/cam/rtc/next`, `/tel/cam/rtc/answer`)। মোবাইল ডাটায় (CGNAT) না চললে `turn.json` দিন (কলের মতোই), নইলে JPEG ব্যবহার করুন।
- ক্যামেরা চালু করতে অ্যাপ স্ক্রিনে খোলা থাকতে হবে (Android নিয়ম); একবার চালু হলে স্ক্রিন বন্ধ থাকলেও চলে। ফোন রিস্টার্ট হলে আবার চালু করতে হবে।

## ব্যবহার
1. অ্যাপ খুলুন। `chat` সার্ভারটা আগে থেকেই আছে (আপনার server.js)।
2. "চালু" চাপুন। নোটিফিকেশনে "JS Server চলছে" দেখাবে।
3. "বাইরের লিংক" টিক দেওয়া থাকলে একটা https লিংক তৈরি হয়, যেটা মোবাইল ডাটাতেও চলে (localhost.run / serveo.net দিয়ে)। একই WiFi-র ফোন http://IP:3000-ও ব্যবহার করতে পারে। লিংক প্রতিবার বদলায়।
4. নতুন সার্ভার: "＋ .js / .zip যোগ করুন"। zip-এ node_modules থাকলে চলবে।
   স্ক্রিপ্ট `process.env.PORT` পড়লে অ্যাপের Port ঘর কাজ করবে।
5. "ব্যাটারি" চেপে JS Server-কে "Don't optimize" দিন, নইলে Android ব্যাকগ্রাউন্ডে বন্ধ করে দিতে পারে।

সার্ভারের ডাটা (messages.json, uploads/) অ্যাপের ভেতরের ফোল্ডারে থাকে।

## 🔑 মাস্টার চাবি (কোন ফোন সার্ভার হবে)
- Server পেজে "🔑 মাস্টার চাবি (এই ফোন সার্ভার)" **ঐ ফোনেই হাতে একবার** অন করতে হয় (নিশ্চিতকরণ ডায়ালগ আসে)। অন না থাকলে সেই ফোন Controller এর কোনো কমান্ড (চালু/বন্ধ/CCTV) মানে না, "Telephone সার্ভার চালু" বাটনও কাজ করে না, আর `RemoteService` নিজেই থেমে যায়।
- চাবি অন করলে ফোনটি Firebase এ `jsserver/host` এ নিজের আইডি লেখে। পরে অন্য ফোনে চাবি অন করলে আগের ফোন নিজে থেকে চাবি ছেড়ে দেয়। তাই একসাথে দুই ফোন সার্ভার হয় না।
- এই আপডেটের পর পুরনো "দূর থেকে চালু" সেটিং আর ধরা হয় না: সার্ভার ফোনে চাবি একবার আবার অন করতে হবে। Controller ফোনে চাবি অন করবেন না।

## Controller (দূর থেকে নিয়ন্ত্রণ)
- **সার্ভার বন্ধ/চালু**: controller পেজ (`github.io`) এর মেনুতে "⏻ সার্ভার বন্ধ করুন" (PIN লাগে) → ফোন chat server বন্ধ করে (CC Camera নিজে থেকে ক্যামেরা ছেড়ে দেয় ও সার্ভার ফিরলে আবার চালু হয়), Firebase এ `state: stopped` লেখে। এরপর পেজ নিজে থেকে আর চালু করে না; উপরের ডটে চাপলে (PIN দিয়ে) আবার চালু হয়। ফোনে "দূর থেকে চালু" অন থাকতে হবে। `control` এ `cmd: "stop"` পাঠানো হয় (না থাকলে আগের মতো start)।
- **CC Camera বন্ধ/চালু**: মালিকের কন্ট্রোল বারে "⏹ ক্যামেরা বন্ধ" / "▶ ক্যামেরা চালু করুন" (`camOn`)। ক্যামেরা ছেড়ে দেয়, সার্ভিস ও নোটিফিকেশন থাকে।
- **TURN**: সেটিং এ "TURN সার্ভার চালু" সুইচ (`turnOn`)। ডিফল্টে ফ্রি Open Relay কোডে বসানো (`DEFAULT_TURN` in `tel.js`), নিজের TURN দিলে সেটাই চলে।
- WebRTC <-> JPEG মোড বদলে ক্যামেরা না খুললে আগের মোডে ফিরে যায়, সার্ভিস বন্ধ হয় না।
- সার্ভার বন্ধ/চালু বা রিস্টার্টে (এমনকি অন্য পোর্টে উঠলেও) CC Camera সার্ভিস বন্ধ হয় না: ~৮ সেকেন্ড সার্ভার না পেলে ক্যামেরা ছেড়ে দেয়, সার্ভার ফিরলে নিজে চালু করে (মালিক আগে ক্যামেরা বন্ধ করে রাখলে বন্ধই থাকে)।

## মোশন অ্যালার্ম (CCTV)
CC Camera ফোন নিজেই ছবির উজ্জ্বলতা দেখে নড়াচড়া ধরে (`MotionDetector`, সেকেন্ডে ~৪ বার, প্রায় কোনো CPU/ব্যাটারি লাগে না; WebRTC ও JPEG দুই মোডেই চলে)। নড়াচড়া ধরা পড়লে:
- **CCTV গ্রুপে** `🚨 CCTV: সামনে নড়াচড়া ধরা পড়েছে (সময়)` মেসেজ যায় (`POST /tel/cam/motion`, শুধু 127.0.0.1; সার্ভার `motionGap` সেকেন্ডে একটার বেশি পাঠায় না)।
- **Controller ফোনে** `PushService` আলাদা "CCTV alerts" চ্যানেলে জোরে নোটিফিকেশন দেয় (শব্দ + ভাইব্রেশন, লক স্ক্রিনেও, অ্যাপ খোলা থাকলেও)।
- **ক্যামেরা ফোনের টর্চ** জ্বলে ওঠে, শেষ নড়াচড়ার `motionHold` সেকেন্ড পর নিজে নিভে যায় (শুধু পেছনের ক্যামেরা)।
- **অন্ধকারে**: ছবি খুব অন্ধকার হলে (`night` মোড) ক্যামেরা বাড়তি এক্সপোজার (~+2 EV) নেয়; নড়াচড়া ধরা পড়লে **আগে লাইট জ্বলে**, ০.৭ সেকেন্ড পর ছবি তোলা হয়, আর মানুষ চেনার আগে ছবি উজ্জ্বল করা হয় (কম স্কোরও গ্রহণ হয়, তাই সামনে/পেছনে/ছায়ায় থাকা মানুষও ধরা পড়ে)। প্রথমবার না ধরলে ২ বার আবার চেষ্টা। লাইট নেই (সামনের ক্যামেরা) আর খুব অন্ধকার হলে মিস না করতে সাধারণ নড়াচড়া অ্যালার্ম যায়, ছবিও উজ্জ্বল করে পাঠানো হয়।
- JPEG মোডে অ্যালার্মের ছবি এখন ঠিক ওই মুহূর্তের নতুন ফ্রেম (আগে ২.৫ সেকেন্ড পর্যন্ত পুরনো হতে পারত)।
- সব নিয়ন্ত্রণ মালিকের **⚙️ CCTV সেটিং → 🚨 মোশন অ্যালার্ম**: ডিটেক্ট চালু/বন্ধ (`motion`), লাইট চালু/বন্ধ (`motionTorch`), সংবেদনশীলতা (`motionSens`), লাইট থাকার সময় (`motionHold`), মেসেজের বিরতি (`motionGap`)। ডিফল্টে সব চালু।
- টর্চ জ্বললে/নিভলে ৪ সেকেন্ড ডিটেক্ট থামে, যাতে লাইটের কারণে বারবার ভুল অ্যালার্ম না হয়।

**ব্যাটারি সেফ মোড:** এই মোডে শুধু নিশ্চিত **মানুষ** ধরা পড়লেই ছবি ও মেসেজ যায়। নড়াচড়া হলেও মানুষ না পেলে (বিড়াল, ছায়া, পর্দা), অথবা মানুষ চেনার মডেল/ছবি না পাওয়া গেলে কোনো অ্যালার্ম যায় না।

## নাম দেওয়া / Allow করা (CCTV ছবি)
CCTV গ্রুপের অ্যালার্ম ছবিতে **চেপে ধরে রাখলে** (মালিকের জন্য) দুটো অপশন আসে:
- **🏷 নাম দিন**: ছবির সবচেয়ে বড় (কাছের) ব্যক্তিকে চিনে রাখে। পরে ক্যামেরার সামনে এলে মেসেজে নাম আসে (যেমন 🚨 CCTV: রাসেল ধরা পড়েছেন)।
- **✅ Allow**: ওই ব্যক্তি সামনে এলে আর ছবি তোলা/পাঠানো হয় না, অ্যালার্ম ও লাইটও হয় না। ভুল হলে "চেনা তালিকা থেকে বাদ দিন"।
চেনা হয় ফোনেই (PersonDetector + MobileNetV3 embedding, ssets/models/embedder.tflite, CI নামায়); ছবি/ডাটা বাইরে যায় না। এটা পোশাক-চেহারার সাদৃশ্য (মুখ-চেনা নয়), তাই পোশাক বদলালে আবার চেনাতে হতে পারে; কাছাকাছি পোশাকের দুজনকে গুলিয়ে ফেলতে পারে। ডাটা: cctv_people.json, cctv_emb.json। শুধু নতুন অ্যালার্ম ছবিতে কাজ করে।
## CCTV অ্যালার্ম: ফুল-স্ক্রিন + সাইরেন (Controller ফোন)
CCTV গ্রুপে অ্যালার্ম (মানুষ/নড়াচড়া) এলে Controller ফোনে — অ্যাপ বন্ধ বা ফোন লক থাকলেও — স্ক্রিন জ্বলে AlertActivity ফুল-স্ক্রিনে ছবি ও মেসেজ দেখায়, আর অ্যাম্বুলেন্সের মতো সাইরেন বাজে (Siren.java, কোডে বানানো, ALARM ভলিউম: সাইলেন্টেও বাজে, চলার সময় ভলিউম সর্বোচ্চ হয়, শেষে আগের ভলিউম ফিরে আসে)। বন্ধ হয়: "সাইরেন বন্ধ" বাটন / নোটিফিকেশন সরালে / চ্যাট খুললে / ৬০ সেকেন্ড পর। নোটিফিকেশন খুললেও পুরো ছবি দেখা যায় (BigPicture)। CC Camera ফোনে সাইরেন/ফুল-স্ক্রিন হয় না।
ফোনে একবার চালু করে নিন: নোটিফিকেশন অনুমতি, "অন্য অ্যাপের উপরে দেখান" (Display over other apps), "Full-screen notifications" অনুমতি, এবং ব্যাটারি "Don't optimize"।

### CCTV — আরও সেটিং (প্রতিটার আলাদা সুইচ, ⚙️ CCTV সেটিং এ)
- **ডিটেকশন মোড:** নড়াচড়া / শুধু মানুষ (একটাই চালু)। **শিডিউল** (`dSched`), **জোন** বাম/মাঝ/ডান (`zone`)।
- **সাইরেন (কন্ট্রোলার ফোনে):** ভলিউম বুস্ট, সময় (৫/১০/৩০ সে. বা বন্ধ না করা পর্যন্ত), অ্যালার্ম স্ক্রিনে "কথা বলুন" বাটন।
- **স্মার্ট:** অচেনা মানুষ (`stranger`), লাইন ক্রস (`lineCross`, `lineDir`), ঘোরাঘুরি (`loiter`), জীবজন্তু (`objAnimal`), যানবাহন (`objVehicle`), ফেলে যাওয়া ব্যাগ (`objBag`)। লাইন ক্রস / ঘোরাঘুরি / ব্যাগ শুধু "শুধু মানুষ" মোডে।
- **ছবি/ভিডিও/সতর্কতা:** ছবিতে বক্স+সময় (`photoBox`), ৩টা ছবি (`photoMulti`), আগে-পরের ভিডিও ক্লিপ (`clip`), ব্যাটারি/নেট সতর্কতা (`devWarn`), ক্যামেরা অফলাইন সতর্কতা (`offlineWarn`)।
- সার্ভারে `POST /tel/cam/motion?kind=stranger|cross|loiter|object|sys|extra&txt=...` — প্রতিটা `kind` এর আলাদা মেসেজ-বিরতি।

## Helper as a personal agent (owner only)

Write a short command to **Helper** in the Telephone chat; the owner's phones carry it out. No AI key is needed for the plain commands.

| Command (English / Banglish / Bangla) | What happens |
|---|---|
| `flash on` / `flash off` | flashlight of the server phone |
| `cctv flash on` / `cctv flash off` | light of the CCTV camera |
| `cctv chalu` / `cctv bondho` | CCTV camera on / paused |
| `cctv front camera` / `cctv back camera` | switch camera side |
| `cctv quality low / mid / high` | stream quality |
| `cctv motion / recording / stranger / animal / vehicle / bag on-off` | the matching alert or recording switch |
| `cctv status` | camera state |
| `ফোন খুঁজে দাও` / `phone ring stop` | server phone rings loudly for one minute |
| `help` | list of commands |

Anything else that sounds like an order is passed to the AI, which may answer with one `[[CMD {json}]]` line; the server re-checks every field before acting.
Only the owner (first registered user) can run commands. How it works: `tel.js` (`agentParse` / `agentRun`) -> `/tel/cam/wake` -> `CamWake.java` (flashlight, ring) and the existing camera settings long-poll (CCTV).

## CCTV person alerts: body size, allowed people, light

- A person counts only when a big part of the body is visible (chest-to-neck or waist-down close up, or a whole person that is tall enough in the picture). A hand, an arm or a peeping head is ignored. The "সংবেদনশীলতা" switch only moves this limit a little.
- Long-press an alert photo in the CCTV group: **Allow** (with a name) or **name** the person. An allowed person in front of the camera gives a normal photo message with the name and **no siren** (one per 30 s at most); anybody else still raises the siren alert. Named-but-not-allowed people keep the alarm and are called by name.
- The movement light (if switched on) goes off 3 s after it came on (setting "লাইট কতক্ষণ জ্বলবে": 3 s default) and does not light again for 10 s, so it does not blink.

## ☁️ Cloud মোড (Firebase ডাটা + Cloudinary ফাইল)
Controller (মালিক) থেকে ⋮ → **ফাইল সেভ মোড** → **☁️ Cloud** চাপলেই পুরো অ্যাপের (Telephone, CCTV ছবি/ক্লিপ, status সব) জন্য একসাথে বদলায়। আগের মোড (সব Server / Drive) আগের মতোই থাকে; আবার সেটা বেছে নিলেই ফিরে যায়।
- **ফাইল** (ছবি, ভিডিও, অডিও, CCTV ক্লিপ, ডকুমেন্ট): ফোনে এসে সঙ্গে সঙ্গে **Cloudinary** তে (`de2w78yxh`, preset `ml_default`, RasFocus-এর মতোই) চলে যায়, ফোন থেকে মুছে যায়। দেখা/ডাউনলোড সরাসরি Cloudinary থেকে। ফাইল সর্বোচ্চ ১০০ MB (Cloudinary ফ্রি: ছবি/ফাইল ~১০ MB, ভিডিও ~১০০ MB)। বদলাতে `server.js`-এর পাশে `cloudinary.json`: `{"cloud_name":"...","upload_preset":"...","api_key":"...","api_secret":"..."}`। api_key/secret শুধু **মোছার** জন্য লাগে, না দিলে মুছলে Cloudinary তে ফাইল থেকে যায়।
- **ডাটা** (`telephone.json` = মেসেজ/ইউজার/গ্রুপ, `cctv_people.json`, `cctv_emb.json`): প্রতি পরিবর্তনের ~৬ সেকেন্ডের মধ্যে **Firebase Realtime Database** (`jsserver/data/*`) এ কপি হয়। সার্ভার চালুর সময় Firebase নতুন হলে সেখান থেকে ফেরত নেয় (ফোন বদলালে/মুছলে সব ফিরে আসে)। মোড বদলের সময় Firebase লেখা যায় কি না দেখে মেসেজ দেয়।
- Firebase Rules এ এটা লাগবে: `"jsserver": { ".read": "auth != null", ".write": "auth != null" }` (anonymous login যেমন RemoteService করে)।
- `bot.json` (AI key) Firebase এ যায় না।

## Server পাসওয়ার্ড = Controller PIN
Server পেজে ঢোকার পাসওয়ার্ড আর Controller (ওয়েব পেজ) এর PIN এখন একই নম্বর। ডিফল্ট `1111` (`ServerPass.DEFAULT`)। Server পেজের সেটিংসে নম্বর বদলে \"পাসওয়ার্ড সেভ করুন\" চাপলে দুই জায়গাতেই নতুন নম্বর লাগবে।

## Remote screen (Controller ফোনকে পুরো কন্ট্রোল করে)
Server পেজের সেটিংসে দুটো আলাদা টগল (দুটোই ডিফল্টে বন্ধ):
- **স্ক্রিন শেয়ার**: চাপলে Android নিজে \"স্ক্রিন রেকর্ড/কাস্ট\" অনুমতি চায় (একবার ফোনেই দিতে হয়)। তারপর অন্য অ্যাপ, হোম স্ক্রিন সহ পুরো স্ক্রিন Controller লাইভ দেখে (`ScreenShareService`, ছবি শুধু কেউ দেখলে তৈরি হয়)।
- **Controller কে ইনপুট দিতে দিন**: টাচ, সোয়াইপ, লং-প্রেস, টাইপ, Back/Home/Recents/Notification/Lock। এর জন্য Accessibility → \"JS Server Remote Control\" একবার চালু করতে হয় (`ControlAccessibilityService`)।
Controller: Telephone মেনু (⋮) → \"🖥 ফোন কন্ট্রোল\" (শুধু মালিক)। এন্ডপয়েন্ট: `/tel/scr/info`, `/tel/scr/frame`, `/tel/scr/input` (মালিক), আর `/tel/scr/push|state|poll` (শুধু 127.0.0.1)। ফোনের টগল বন্ধ থাকলে সার্ভার ও অ্যাপ দুই জায়গাতেই ইনপুট ফেলে দেয়। `ui.html` বদলেছে, তাই `raseledutools.github.io/telephone/index.html` এও কপি করুন।

## Offline work (camera phone keeps working without internet)

Switch **অফলাইন ওয়ার্ক** in the CCTV settings (set it before the internet goes, nobody can change it while the phone is cut off). WebRTC mode.

- `NetWatch` checks real internet access (Google "204" page, two misses = down). While it is down: recording goes on whatever the schedule says, finished videos stay in the phone's `cctv` folder (not handed to the chat server), a person alert rings the siren on the camera phone itself for 20 s (switch: `offlineSiren`, not for allowed people).
- Offline behaviour switches (controller CCTV settings, shown when offline work is on; ON = done while offline, OFF = the normal setting decides): `offlineRecord` (record whatever the schedule says), `offlineHold` (keep videos here until the internet is back), `offlineSiren`, `offlineVoice` (the sentence the owner wrote in the voice setting is spoken on the camera phone; while offline only a voice installed on the phone is used: Bangla if installed, else the English warning), `offlineLight`, `offlineChime` (door chime + kept picture copy).
- Storage limit `offlineCapGB` (2 / 5 / 10 / 20 GB): when the pile is bigger the oldest videos are deleted first.
- When the internet is back: the Drive queue forgets its waiting times (`/tel/cam/netup`), the held videos upload at once (oldest first, still honouring the Wi-Fi / charging switches), they land in the CCTV group and the Drive queue removes the phone copies. One summary message goes to the group (how long it was away, how many person alerts, videos uploading, videos dropped for the limit).
- Not possible: live view and notifications to the controllers while the camera phone has no internet.
