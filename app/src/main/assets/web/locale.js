/* The app is English-only. t() keeps call sites readable and fills {name} placeholders. */
(() => {
  'use strict';
  const t = (text, args = {}) => String(text ?? '').replace(/\{([a-zA-Z]+)\}/g, (token, name) => Object.hasOwn(args, name) ? String(args[name]) : token);
  document.documentElement.lang = 'en';
  window.MobileCodexLocale = {t, language: () => 'en', apply() {}};
})();
