/* What Android's WebView lacks before version 97. UpdateWebViewActivity.java names the oldest one that can show the screen. */
const add = (type, name, value) => type[name] || Object.defineProperty(type, name, {value, writable: true, configurable: true});
for (const type of [Array.prototype, String.prototype]) add(type, 'at', function (i) { return this[i < 0 ? this.length + i : i]; });
add(Array.prototype, 'findLast', function (test) { for (let i = this.length; i--;) if (test(this[i], i, this)) return this[i]; });
add(Object, 'hasOwn', (object, key) => Object.prototype.hasOwnProperty.call(object, key));
