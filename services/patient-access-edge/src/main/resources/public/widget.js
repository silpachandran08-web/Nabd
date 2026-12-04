/* Nabd booking widget: <script src="https://HOST/public/v1/widget.js" data-site="your-slug" async></script> */
(function () {
  var s = document.currentScript;
  if (!s) return;
  var slug = s.getAttribute("data-site");
  if (!slug || !/^[a-z0-9-]{3,40}$/.test(slug)) return;
  var f = document.createElement("iframe");
  f.src = new URL(s.src).origin + "/public/v1/sites/" + slug + "/embed";
  f.title = "Book an appointment";
  f.style.cssText = "width:100%;max-width:480px;height:640px;border:0";
  f.setAttribute("loading", "lazy");
  s.parentNode.insertBefore(f, s);
})();
