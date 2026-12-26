#!/usr/bin/env node
/* Serves the packaged screen with the mock engine, on this computer only:
     node tools/preview/server.cjs   →   http://127.0.0.1:8765/?scene=team&theme=dark */
'use strict';
const http = require('node:http'), fs = require('node:fs'), path = require('node:path');
const web = path.resolve(__dirname, '../../app/src/main/assets/web');
const types = {'.css': 'text/css', '.js': 'application/javascript', '.html': 'text/html', '.png': 'image/png', '.svg': 'image/svg+xml', '.woff2': 'font/woff2', '.json': 'application/json', '.webp': 'image/webp'};
function createServer() {
  return http.createServer((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    const send = (status, body, type = 'text/plain') => { res.writeHead(status, {'Content-Type': type + (/^text|javascript|json/.test(type) ? '; charset=utf-8' : ''), 'Cache-Control': 'no-store'}); res.end(body); };
    try {
      if (url.pathname === '/' || url.pathname === '/index.html') return send(200, fs.readFileSync(path.join(web, 'index.html'), 'utf8').replace('<!-- host:scripts -->', '<script src="/mock.js"></script>'), 'text/html');
      if (url.pathname === '/favicon.ico') { res.writeHead(204); return res.end(); }
      if (url.pathname === '/mock.js') return send(200, fs.readFileSync(path.join(__dirname, 'mock.js')), 'application/javascript');
      // Pictures the mock engine talks about: any id gives the same small drawing.
      if (url.pathname.startsWith('/images/')) return send(200, '<svg xmlns="http://www.w3.org/2000/svg" width="800" height="600"><rect width="800" height="600" fill="#9db7c9"/><circle cx="590" cy="180" r="70" fill="#f6e3a1"/><path d="M0 600V430l220-150 180 130 160-90 240 170v110z" fill="#4f6b62"/></svg>', 'image/svg+xml');
      const file = path.normalize(path.join(web, decodeURIComponent(url.pathname)));
      if (!file.startsWith(web + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile()) return send(404, 'Not found');
      return send(200, fs.readFileSync(file), types[path.extname(file)] || 'application/octet-stream');
    } catch (error) { return send(500, String(error)); }
  });
}
module.exports = {createServer};
if (require.main === module) { const server = createServer(); server.listen(Number(process.env.PORT || 8765), '127.0.0.1', () => console.log('Preview: http://127.0.0.1:' + server.address().port + '/?scene=home')); }
