// Компактная сборка для Canvas: без комментариев и лишних пробелов.
// Зачем: Gemini, создавая Canvas, заново выводит весь файл своей моделью. Полная версия (~96 тыс. токенов)
// в один ответ не помещается, и Gemini молча выкидывает куски кода. Компактная помещается целиком.
// Запуск: cd tools && npm install && npm run canvas  →  dist/translator-canvas.html
const fs = require('fs');
const path = require('path');
const { minify } = require('html-minifier-terser');

const SRC = path.join(__dirname, '..', 'index.html');
const OUT_DIR = path.join(__dirname, '..', 'dist');
const OUT = path.join(OUT_DIR, 'translator-canvas.html');

(async () => {
    // В index.html номер прошлой сборки уже вписан (см. ниже): для сборки и хэша возвращаем 0
    const srcBuildLine = /\bvar APP_BUILD = \d+;/;
    const src = fs.readFileSync(SRC, 'utf8');
    if ((src.match(new RegExp(srcBuildLine, 'g')) || []).length !== 1) throw new Error('Не нашёл var APP_BUILD = … (ровно один раз) в index.html');
    let html = src.replace(srcBuildLine, 'var APP_BUILD = 0;');
    // Встроенные стили (~30 КБ) заменяем загрузкой Tailwind с CDN, как в ранних версиях: так файл заметно короче
    // и Gemini воспроизводит его целиком. Запуск чуть медленнее, зато Canvas собирается без потерь
    const config = require('./tailwind.config.js');
    html = html.replace(/<style id="tailwind">[\s\S]*?<\/style>/, () =>
        `<script src="https://cdn.tailwindcss.com"></script>\n<script>if (window.tailwind) tailwind.config = ${JSON.stringify(config)};</script>`);
    if (!html.includes('cdn.tailwindcss.com')) throw new Error('Не нашёл блок встроенных стилей');
    let out = await minify(html, {
        collapseWhitespace: true,
        conservativeCollapse: true,
        removeComments: true,
        minifyCSS: true,
        // Только убрать комментарии и пробелы: никаких «умных» сжатий, которые меняют логику.
        // Глобальные имена (apiKey, __firebase_config и т. п.) не переименовываются
        minifyJS: { compress: false, mangle: { toplevel: false }, format: { comments: false } }
    });
    // Строка с ключом — ровно в том виде, в каком её ищет окно Gemini, чтобы подставить доступ к API
    const keyLine = /const apiKey\s*=\s*""\s*[,;]/;
    if (!keyLine.test(out)) throw new Error('Не нашёл объявление apiKey в сжатом коде');
    out = out.replace(keyLine, 'const apiKey = ""; // Автоматически подставляется средой Canvas\n');
    // Номер сборки = время сборки в мс. Код не менялся — номер прежний, чтобы «Проверить обновления»
    // не предлагало то же самое ещё раз. Рядом version.json: его читает кнопка обновления в настройках
    const buildLine = /\bAPP_BUILD\s*=\s*0\b/;
    if ((out.match(new RegExp(buildLine, 'g')) || []).length !== 1) throw new Error('Не нашёл APP_BUILD = 0 (ровно один раз)');
    const hash = require('crypto').createHash('sha256').update(out).digest('hex').slice(0, 16);
    const VERSION = path.join(OUT_DIR, 'version.json');
    let prev = {};
    try { prev = JSON.parse(fs.readFileSync(VERSION, 'utf8')); } catch {}
    const build = prev.hash === hash && prev.build ? prev.build : Date.now();
    out = out.replace(buildLine, `APP_BUILD=${build}`);
    fs.mkdirSync(OUT_DIR, { recursive: true });
    fs.writeFileSync(OUT, out);
    fs.writeFileSync(VERSION, JSON.stringify({ build, hash, date: new Date(build).toISOString() }, null, 2) + '\n');
    // Тот же номер — в index.html: его вставляют в Canvas вручную (основной способ установки), и без номера
    // он считал себя «версией для разработки», а «Проверить обновления» предлагало ту же самую сборку
    const stamped = src.replace(srcBuildLine, `var APP_BUILD = ${build};`);
    if (stamped !== src) fs.writeFileSync(SRC, stamped);
    console.log(`сборка ${build} (${new Date(build).toISOString()})${build === prev.build ? ', код не менялся' : ''}`);
    const cyr = (out.match(/[а-яёА-ЯЁ]/g) || []).length;
    const tokens = Math.round((out.length - cyr) / 4 + cyr / 2);
    console.log(`${path.relative(process.cwd(), OUT)}: ${(out.length / 1024).toFixed(0)} КБ, ~${tokens} токенов (было ${(html.length / 1024).toFixed(0)} КБ)`);
})();
