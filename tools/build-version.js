// Номер сборки для «Настройки → Проверить обновления».
// Запуск после правок index.html: cd tools && npm run stamp  →  номер в index.html (APP_BUILD) и version.json
// Номер = время сборки в мс. Код не менялся — номер прежний, чтобы проверка не предлагала то же самое ещё раз.
// Хэш считается по index.html с APP_BUILD = 0, поэтому сам вписанный номер на него не влияет
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');

const SRC = path.join(__dirname, '..', 'index.html');
const VERSION = path.join(__dirname, '..', 'version.json');
const BUILD_LINE = /\bvar APP_BUILD = \d+;/;

const src = fs.readFileSync(SRC, 'utf8');
if ((src.match(new RegExp(BUILD_LINE, 'g')) || []).length !== 1) throw new Error('Не нашёл var APP_BUILD = … (ровно один раз) в index.html');
if (!/const apiKey\s*=\s*""/.test(src)) throw new Error('Не нашёл const apiKey = "" — без него Canvas не подставит доступ к API');
const hash = crypto.createHash('sha256').update(src.replace(BUILD_LINE, 'var APP_BUILD = 0;')).digest('hex').slice(0, 16);
let prev = {};
try { prev = JSON.parse(fs.readFileSync(VERSION, 'utf8')); } catch {}
const build = prev.hash === hash && prev.build ? prev.build : Date.now();
const stamped = src.replace(BUILD_LINE, `var APP_BUILD = ${build};`);
if (stamped !== src) fs.writeFileSync(SRC, stamped);
fs.writeFileSync(VERSION, JSON.stringify({ build, hash, date: new Date(build).toISOString() }, null, 2) + '\n');
console.log(`сборка ${build} (${new Date(build).toISOString()})${build === prev.build ? ', код не менялся' : ''}`);
