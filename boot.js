/* boot.js — загрузчик GemTranslate. В Canvas лежит только маленькая заглушка (stub.html): она скачивает этот файл
 * с GitHub и запускает. Поэтому и загрузчик, и переводчик обновляются без правки Canvas.
 * Сам переводчик не здесь. В первый раз кнопка «Установить переводчик» скачивает
 * последнюю версию с GitHub и сохраняет её в хранилище Canvas; потом загрузчик сразу открывает её вместо себя, в этом же окне: так у переводчика те же
 * разрешения, что у Canvas (микрофон — SpeechRecognition, камера — navigator.mediaDevices.getUserMedia).
 * Новые версии скачиваются в фоне и открываются со следующего запуска. Обновлять этот файл в Canvas не нужно. */
(function () {
// Ключ, который Canvas подставил в заглушку (const apiKey = ""), передаём переводчику
const KEY = typeof apiKey !== 'undefined' ? apiKey : '';

/* Свой экран: заглушка в Canvas пустая */
const css = document.createElement('style');
css.setAttribute('data-gt-loader', '');
css.textContent = `
  html, body { margin: 0; height: 100%; background: #151518; color: #E3E3E3; font: 16px "Google Sans", Roboto, sans-serif; }
  #gt-wait { height: 100%; display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 18px; text-align: center; padding: 24px; box-sizing: border-box; }
  #gt-ring { width: 44px; height: 44px; border: 4px solid #2c2c33; border-top-color: #A8C7FA; border-radius: 50%; animation: gt-spin 0.9s linear infinite; }
  @keyframes gt-spin { to { transform: rotate(360deg); } }
  #gt-install { display: none; background: #A8C7FA; color: #062E6F; border: 0; border-radius: 24px; padding: 12px 28px; font: inherit; font-weight: 500; }
`;
document.head.appendChild(css);
const wait = document.createElement('div');
wait.id = 'gt-wait';
wait.setAttribute('data-gt-loader', '');
wait.innerHTML = '<div id="gt-ring"></div><div id="gt-text">Открываю переводчик…</div><button id="gt-install" type="button">Установить переводчик</button>';
document.body.appendChild(wait);

// Свой документ, а не gt_update: тот разбирает и чистит сама вставленная версия переводчика
const UPDATE_DOC = 'gt_loader';
const SOURCES = [
  'https://raw.githubusercontent.com/lredi1337/GemTranslate/main/',
  'https://cdn.jsdelivr.net/gh/lredi1337/GemTranslate@main/'
];
const store = { fs: null, ref: null };

async function fetchFile(name) {
  for (const base of SOURCES) {
    const ctrl = new AbortController();
    const timer = setTimeout(() => ctrl.abort(), 20000);
    try {
      const r = await fetch(base + name + '?t=' + Date.now(), { cache: 'no-store', signal: ctrl.signal });
      if (r.ok) return await r.text();
    } catch (e) {} finally { clearTimeout(timer); }
  }
  throw new Error('unreachable');
}
/** index.html с GitHub; build — какой номер ждём (null — любой) */
async function fetchBuild(build) {
  const code = await fetchFile('index.html');
  const m = code.match(/\bAPP_BUILD\s*=\s*(\d+)/);
  if (!m || !/const apiKey\s*=\s*""/.test(code) || (build && +m[1] !== build)) throw new Error('bad build');
  return { build: +m[1], code };
}

async function pack(code) {
  if (typeof CompressionStream === 'undefined') return { raw: code };
  const buf = new Uint8Array(await new Response(new Blob([code]).stream().pipeThrough(new CompressionStream('gzip'))).arrayBuffer());
  let bin = '';
  for (let i = 0; i < buf.length; i += 0x8000) bin += String.fromCharCode.apply(null, buf.subarray(i, i + 0x8000));
  return { gz: btoa(bin) };
}
async function unpack(d) {
  if (typeof d.raw === 'string') return d.raw;
  const bin = atob(d.gz);
  const buf = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) buf[i] = bin.charCodeAt(i);
  return await new Response(new Blob([buf]).stream().pipeThrough(new DecompressionStream('gzip'))).text();
}

/* Хранилище Canvas: тот же документ, что у вставленной версии переводчика */
async function openStore() {
  if (typeof __firebase_config === 'undefined' || !__firebase_config) return null;
  const FB = 'https://www.gstatic.com/firebasejs/11.6.1/';
  const [{ initializeApp }, authMod, fs] = await Promise.all([
    import(FB + 'firebase-app.js'), import(FB + 'firebase-auth.js'), import(FB + 'firebase-firestore.js')
  ]);
  const config = typeof __firebase_config === 'string' ? JSON.parse(__firebase_config) : __firebase_config;
  const app = initializeApp(config, 'gt-loader');
  const auth = authMod.getAuth(app);
  if (typeof __initial_auth_token !== 'undefined' && __initial_auth_token) await authMod.signInWithCustomToken(auth, __initial_auth_token);
  else await authMod.signInAnonymously(auth);
  const uid = auth.currentUser && auth.currentUser.uid;
  if (!uid) return null;
  const appId = typeof __app_id !== 'undefined' && __app_id ? String(__app_id) : 'default-app-id';
  store.fs = fs;
  store.ref = fs.doc(fs.getFirestore(app), 'artifacts', appId, 'users', uid, 'translator', UPDATE_DOC);
  const snap = await fs.getDoc(store.ref);
  return snap.exists() ? snap.data() : null;
}
function patchDoc(data, merge) {
  if (!store.ref) return Promise.resolve(false);
  return store.fs.setDoc(store.ref, data, merge ? { merge: true } : undefined).then(() => true, () => false);
}
async function saveBuild(build, code) {
  return patchDoc(Object.assign({ build, tries: 0, ok: 0, ts: Date.now() }, await pack(code)));
}

/* Переводчик видит window.__gtLoader: сохраняет через него скачанное обновление и отмечает, что запустился */
window.__gtLoader = { save: saveBuild, ok: (build) => { patchDoc({ ok: build }, true); } };

/**
 * Открыть переводчик в этой же странице. Страницу не подменяем целиком (document.open стирает то,
 * что Gemini вставляет в окно Canvas, и Gemini перезапускает Canvas по кругу): убираем только своё
 * и добавляем разметку и скрипты переводчика рядом с тем, что вставил Gemini
 */
let launched = false;
function launch(code) {
  if (launched) return;
  launched = true;
  // apiKey уже объявлен в заглушке (тем значением, что дал Canvas) — второе объявление было бы ошибкой
  code = code.replace(/const apiKey\s*=\s*""\s*;?/, () => typeof apiKey !== 'undefined' ? '/* apiKey — из заглушки */' : 'const apiKey = ' + JSON.stringify(KEY) + ';');
  const doc = new DOMParser().parseFromString(code, 'text/html');
  const root = document.documentElement;
  for (const at of Array.from(doc.documentElement.attributes)) root.setAttribute(at.name, at.value);
  for (const at of Array.from(doc.body.attributes)) document.body.setAttribute(at.name, at.value);
  document.querySelectorAll('[data-gt-loader]').forEach((el) => el.remove());
  if (doc.title) document.title = doc.title;
  // Скрипты из разобранного файла не выполняются — создаём их заново, по порядку
  const scripts = [];
  const move = (from, to) => {
    for (const node of Array.from(from.childNodes)) {
      if (node.nodeName === 'TITLE') continue;
      if (node.nodeName === 'SCRIPT') {
        const s = document.createElement('script');
        for (const at of Array.from(node.attributes)) s.setAttribute(at.name, at.value);
        s.textContent = node.textContent;
        scripts.push([s, to]);
        continue;
      }
      to.appendChild(document.importNode(node, true));
    }
  };
  move(doc.head, document.head);
  move(doc.body, document.body);
  // Скрипты — после разметки: переводчик ищет свои кнопки сразу при запуске
  for (const [s, to] of scripts) to.appendChild(s);
}

/** В фоне: вышла сборка новее сохранённой — скачиваем, откроется со следующего запуска */
async function refreshInBackground(have) {
  try {
    const v = JSON.parse(await fetchFile('version.json'));
    const build = +v.build;
    if (!build || build <= have.build || build === have.bad) return;
    const fresh = await fetchBuild(build);
    await saveBuild(fresh.build, fresh.code);
  } catch (e) {}
}

/** Сборка отмечает «запустилась» сама (window.__gtLoader.ok), только если умеет. Иначе попытки не считаем */
function canReportOk(code) { return /__gtLoader/.test(code); }

const ui = {
  ring: document.getElementById('gt-ring'),
  text: document.getElementById('gt-text'),
  btn: document.getElementById('gt-install'),
  show(text, button, busy) {
    ui.ring.style.display = busy ? '' : 'none';
    ui.text.textContent = text;
    ui.btn.style.display = button ? 'inline-block' : 'none';
    if (button) ui.btn.textContent = button;
  }
};

/** Кнопка «Установить»: качаем последнюю версию, сохраняем и открываем */
async function install() {
  ui.show('Скачиваю последнюю версию…', null, true);
  try {
    const fresh = await fetchBuild(null);
    const saved = await saveBuild(fresh.build, fresh.code);
    if (!saved) {
      // Хранилища нет — откроется, но в следующий раз снова попросит установить
      ui.show('Хранилище Canvas недоступно: переводчик откроется только сейчас.', null, true);
      await new Promise((r) => setTimeout(r, 1500));
    }
    launch(fresh.code);
  } catch (e) {
    ui.show('Не удалось скачать переводчик. Проверьте интернет.', 'Попробовать ещё раз');
  }
}
ui.btn.addEventListener('click', install);

async function start() {
  let d = null;
  try { d = await openStore(); } catch (e) {}
  const have = { build: 0, bad: d ? +d.bad || 0 : 0 };
  try {
    if (d && (d.gz || typeof d.raw === 'string') && +d.build) {
      const build = +d.build;
      const tries = +d.tries || 0;
      const code = await unpack(d);
      const ok = +d.ok === build || !canReportOk(code);
      if (ok || tries < 3) {
        if (!ok) patchDoc({ tries: tries + 1 }, true);
        have.build = build;
        refreshInBackground(have);
        launch(code);
        return;
      }
      // Установленная версия трижды не запустилась — просим поставить заново (эту номер больше не берём)
      have.bad = build;
      await patchDoc({ bad: build, build: 0, gz: null, raw: null }, true);
      ui.show('Установленная версия не запускается. Поставьте последнюю заново.', 'Установить заново');
      return;
    }
  } catch (e) {}
  ui.show('Переводчик ещё не установлен в этот Canvas.', 'Установить переводчик');
}
start();
})();
