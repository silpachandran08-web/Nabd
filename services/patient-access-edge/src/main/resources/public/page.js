(function () {
  "use strict";
  var T = {
    en: { loading: "Loading...", doctor: "Doctor", date: "Date", times: "Available times", none: "No times on this day.", phone: "Mobile number", send: "Send code",
      code: "Code from SMS", verify: "Verify", who: "Booking for", book: "Confirm booking", confirmed: "Your appointment is confirmed.", requested: "Your request was sent. The clinic will confirm it.",
      taken: "That time was just taken. Please choose another.", bad: "That code is not right.", locked: "Too many tries. Request a new code.", limit: "Too many codes requested. Try again later.",
      reg: "We could not find a record for this number. Please register at the clinic first.", fail: "Something went wrong. Please try again.", notfound: "This page is not available.", pay: "Pay the deposit" },
    hi: { loading: "लोड हो रहा है...", doctor: "डॉक्टर", date: "तारीख", times: "उपलब्ध समय", none: "इस दिन कोई समय नहीं।", phone: "मोबाइल नंबर", send: "कोड भेजें",
      code: "SMS का कोड", verify: "सत्यापित करें", who: "किसके लिए बुकिंग", book: "बुकिंग पक्की करें", confirmed: "आपकी अपॉइंटमेंट पक्की हो गई है।", requested: "आपका अनुरोध भेज दिया गया है। क्लिनिक पुष्टि करेगा।",
      taken: "यह समय अभी भर गया। कृपया दूसरा चुनें।", bad: "कोड सही नहीं है।", locked: "बहुत प्रयास हो गए। नया कोड मँगवाएँ।", limit: "बहुत ज़्यादा कोड माँगे गए। बाद में कोशिश करें।",
      reg: "इस नंबर का रिकॉर्ड नहीं मिला। कृपया पहले क्लिनिक में पंजीकरण करें।", fail: "कुछ गड़बड़ हुई। कृपया फिर कोशिश करें।", notfound: "यह पेज उपलब्ध नहीं है।", pay: "जमा राशि भरें" }
  };
  var parts = location.pathname.split("/").filter(Boolean);
  var widget = parts.indexOf("embed") >= 0;
  var slug = widget ? parts[parts.indexOf("sites") + 1] : parts[parts.length - 1];
  var api = "/public/v1";
  var app = document.getElementById("app");
  var lang = (navigator.language || "en").slice(0, 2) === "hi" ? "hi" : "en";
  var site, session, challenge, doctor, slot, member, state = {};
  function t(k) { return (T[lang] || T.en)[k] || T.en[k]; }
  function el(tag, text, cls) { var e = document.createElement(tag); if (text) e.textContent = text; if (cls) e.className = cls; return e; }
  function clear() { while (app.firstChild) app.removeChild(app.firstChild); }
  function msg(text, err) { var p = el("p", text, err ? "err" : ""); p.setAttribute("role", err ? "alert" : "status"); app.appendChild(p); }
  function call(method, path, body, extra) {
    var h = { "Content-Type": "application/json" };
    if (session) h.Authorization = "Bearer " + session;
    for (var k in extra || {}) h[k] = extra[k];
    return fetch(api + path, { method: method, headers: h, body: body ? JSON.stringify(body) : undefined, cache: "no-store" }).then(function (r) {
      return r.json().catch(function () { return {}; }).then(function (j) { return { status: r.status, body: j }; });
    });
  }
  function header() {
    var r = document.documentElement.style;
    var th = site.theme || {};
    if (th.primary) r.setProperty("--nb-primary", th.primary);
    if (th.accent) r.setProperty("--nb-accent", th.accent);
    if (th.background) r.setProperty("--nb-bg", th.background);
    if (th.text) r.setProperty("--nb-text", th.text);
    document.title = site.clinicName;
    if (site.logoUrl) { var i = el("img"); i.className = "logo"; i.src = site.logoUrl; i.alt = site.clinicName; app.appendChild(i); }
    app.appendChild(el("h1", site.clinicName));
    if (site.introText) app.appendChild(el("p", site.introText));
    if (site.languages.length > 1) {
      var sel = el("select"); sel.setAttribute("aria-label", "Language");
      site.languages.filter(function (l) { return T[l]; }).forEach(function (l) { var o = el("option", l); o.value = l; if (l === lang) o.selected = true; sel.appendChild(o); });
      sel.onchange = function () { lang = sel.value; document.documentElement.lang = lang; render(); };
      if (sel.options.length > 1) app.appendChild(sel);
    }
  }
  function label(text, control) { var l = el("label", text); l.appendChild(el("br")); l.appendChild(control); app.appendChild(l); }
  function render() {
    clear(); header();
    var d = el("select"); site.doctors.forEach(function (x) { var o = el("option", x.name); o.value = x.doctorId; if (x.doctorId === doctor) o.selected = true; d.appendChild(o); });
    var day = el("input"); day.type = "date"; day.value = state.day || new Date().toLocaleDateString("en-CA", { timeZone: site.timeZone });
    label(t("doctor"), d); label(t("date"), day);
    var slots = el("div"); app.appendChild(slots);
    function load() {
      doctor = d.value; state.day = day.value; slots.textContent = "";
      call("GET", "/sites/" + slug + "/availability?doctorId=" + encodeURIComponent(doctor) + "&date=" + encodeURIComponent(day.value)).then(function (r) {
        if (r.status !== 200 || !r.body.slots.length) { slots.appendChild(el("p", t("none"))); return; }
        slots.appendChild(el("p", t("times")));
        r.body.slots.forEach(function (s) {
          var b = el("button", new Date(s).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit", timeZone: site.timeZone }), "slot");
          b.onclick = function () { slot = s; step(); }; slots.appendChild(b);
        });
      });
    }
    d.onchange = load; day.onchange = load; if (site.doctors.length) load();
  }
  function step() {
    clear(); header();
    if (!session) {
      if (!challenge) {
        var ph = el("input"); ph.type = "tel"; ph.autocomplete = "tel"; label(t("phone"), ph);
        var go = el("button", t("send")); app.appendChild(go);
        go.onclick = function () { call("POST", "/auth/otp/request", { phone: ph.value, siteSlug: slug }).then(function (r) {
          if (r.status === 202) { challenge = r.body.challengeId; step(); } else msg(r.status === 429 ? t("limit") : t("fail"), true); }); };
      } else {
        var c = el("input"); c.inputMode = "numeric"; c.autocomplete = "one-time-code"; label(t("code"), c);
        var v = el("button", t("verify")); app.appendChild(v);
        v.onclick = function () { call("POST", "/auth/otp/verify", { siteSlug: slug, challengeId: challenge, code: c.value }).then(function (r) {
          if (r.status === 200) { session = r.body.session; step(); } else { if (r.status === 429) challenge = null; msg(r.status === 429 ? t("locked") : t("bad"), true); } }); };
      }
      return;
    }
    call("GET", "/sites/" + slug + "/members").then(function (r) {
      var ms = (r.body && r.body.members) || [];
      if (!ms.length) { msg(t("reg"), true); return; }
      var m = el("select"); ms.forEach(function (x) { var o = el("option", x.firstName); o.value = x.patientRef; m.appendChild(o); });
      if (ms.length > 1) label(t("who"), m);
      var b = el("button", t("book")); app.appendChild(b);
      var key = (self.crypto && crypto.randomUUID) ? crypto.randomUUID() : String(Date.now()) + Math.random();
      b.onclick = function () { b.disabled = true;
        call("POST", "/bookings", { siteSlug: slug, doctorId: doctor, slotStart: slot, forPatientRef: m.value, via: widget ? "widget" : "web" }, { "Idempotency-Key": key }).then(function (r) {
          b.disabled = false;
          if (r.status === 201) { clear(); header(); msg(r.body.status === "CONFIRMED" ? t("confirmed") : t("requested"));
            if (r.body.deposit && /^https:\/\//.test(r.body.deposit.url)) { var a = el("a", t("pay")); a.href = r.body.deposit.url; a.rel = "noopener"; app.appendChild(a); } }
          else msg(r.status === 409 ? t("taken") : t("fail"), true); }); };
    });
  }
  call("GET", "/sites/" + slug).then(function (r) {
    if (r.status !== 200) { clear(); msg(t("notfound"), true); return; }
    site = r.body; if (site.languages.indexOf(lang) < 0) lang = site.languages[0] || "en"; document.documentElement.lang = lang; render();
  });
})();
