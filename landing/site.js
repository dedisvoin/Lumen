(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const reduce = matchMedia('(prefers-reduced-motion: reduce)');
  const icons = {
    layers: [5, i => {
      const y = 16+i*8;
      return [`<path d="M5 ${y}l27 -13 27 13-27 13Z"/>`, `translateY(${(i-2)*3}px) rotate(${(i-2)*4}deg)`];
    }],
    generic: [11, i => [`<g><ellipse cx="32" cy="32" rx="28" ry="12" transform="rotate(${i*180/11} 32 32)"/></g>`, 'rotate(105deg) scale(1.08)']],
    refs: [7, i => [`<circle cx="${19+i*4.3}" cy="32" r="16.5"/>`, 'rotate(-45deg) scale(1.06)']],
    macro: [9, i => [`<g><rect x="17" y="7" width="30" height="50" rx="3" transform="rotate(${i*11-44} 32 32)"/></g>`, `rotate(${i*8}deg) scale(1.06)`]]
  };
  document.querySelectorAll('.glyph').forEach(svg => {
    const [count, make] = icons[svg.dataset.art];
    for (let i=0; i<count; i++) {
      const [markup,target] = make(i);
      svg.insertAdjacentHTML('beforeend',markup);
      svg.lastElementChild.style.setProperty('--i',i);
      svg.lastElementChild.style.setProperty('--target',target);
    }
  });

  // Navigation and theme
  const root = document.documentElement;
  const theme = $('theme');
  const menu = $('menu-toggle');
  const nav = $('nav');
  const docs = $('docs');
  const mobile = matchMedia('(max-width:760px)');
  function setTheme(dark) {
    root.dataset.theme = dark?'dark':'light';
    theme.setAttribute('aria-pressed',dark);
  }
  setTheme(root.dataset.theme==='dark');
  theme.addEventListener('click',()=>{
    setTheme(root.dataset.theme!=='dark');
    try { localStorage.setItem('lumen-theme',root.dataset.theme); } catch {}
  });
  function setMenu(open) {
    nav.classList.toggle('open',open);
    menu.setAttribute('aria-expanded',open);
    menu.querySelector('use').setAttribute('href',open?'#close':'#menu');
  }
  menu.addEventListener('click',()=>{
    setMenu(!nav.classList.contains('open'));
    if (nav.classList.contains('open')) nav.querySelector('a').focus({preventScroll:true});
  });
  document.addEventListener('focusin',e=>{
    if (nav.classList.contains('open') && !e.target.closest('header')) setMenu(false);
  });
  mobile.addEventListener('change',()=>setMenu(false));
  nav.addEventListener('click',e=>{ if(e.target.closest('a,button')) setMenu(false); });
  document.addEventListener('pointerdown',e=>{
    if (!e.target.closest('header') && nav.classList.contains('open')) setMenu(false);
  });
  document.addEventListener('keydown',e=>{
    if (e.key==='Escape' && nav.classList.contains('open')) {
      setMenu(false);
      menu.focus();
    }
  });

  // Short reference for the landing page. SPEC.md contains the full grammar.
  // file: links open in the browser because local downloads may be ignored.
  if (location.protocol==='file:') {
    document.querySelectorAll('a[href="SPEC.md"]').forEach(link=>{
      link.removeAttribute('download');
      link.target = '_blank';
      link.rel = 'noopener';
      link.querySelector('use').setAttribute('href','#external');
      if (docs.contains(link)) link.firstChild.data = 'Открыть SPEC.md ';
    });
  }
  const entries = [
    ['Первая программа','Сохраните исходный код в текстовый файл с расширением <code>.lm</code>. Выполнение начинается с инструкций верхнего уровня. Отдельная функция <code>main</code> не требуется. Инструкция <code>echo</code> показывает значение в режиме интерпретации.'],
    ['Переменные и типы','Слово <code>let</code> объявляет переменную. После имени можно поставить двоеточие и указать тип. Без аннотации тип значения может меняться. Для проверки текущего типа используйте <code>typeof</code>. Префикс <code>?</code> у типа разрешает значение <code>null</code>.'],
    ['Функции и обобщения','Функция начинается с <code>fn</code>. После имени идут параметры в круглых скобках, затем необязательный тип результата со стрелкой <code>-></code> и двоеточие перед телом. Для возврата значения служит <code>ret</code>. Параметры типов указываются после имени в квадратных скобках.'],
    ['Массивы и ссылки','Элементы массива заключают в фигурные скобки и разделяют запятыми. Индекс указывается в квадратных скобках. Добавить значение можно через <code>append</code>, удалить по индексу — через <code>del</code>. Объявление <code>ref let</code> связывает другое имя с существующей переменной.'],
    ['Препроцессор','Директивы с префиксом <code>#</code> работают до разбора основного кода. Директива <code>#counter</code> создаёт счётчик, <code>#while</code> повторяет фрагмент, <code>#inc</code> увеличивает счётчик на единицу.'],
    ['Режимы компилятора','Передайте путь к файлу через <code>-f</code>. Для интерпретации добавьте <code>-r</code>, для генерации C++17 — <code>-c</code>. Флаг <code>-build</code> запускает нативную сборку с помощью Clang. Различия между режимами описаны в спецификации.']
  ];
  $('topics').innerHTML = entries.map(([name,body],i) =>
    `<details ${i===0?'open':''}><summary>${name}</summary><p>${body}</p></details>`
  ).join('');
  document.querySelectorAll('[data-doc]').forEach(button=>button.addEventListener('click',()=>{
    if (mobile.matches && nav.contains(button)) menu.focus();
    docs.showModal();
  }));
  $('dismiss').addEventListener('click',()=>docs.close());
  docs.querySelector('a[href="#start"]').addEventListener('click',()=>docs.close());
  docs.addEventListener('click',e=>{
    if (e.target!==docs) return;
    const r = docs.getBoundingClientRect();
    if (e.clientX<r.left || e.clientX>r.right || e.clientY<r.top || e.clientY>r.bottom) docs.close();
  });

  // Copy works with a local file or with the Clipboard API on HTTPS.
  let hideFeedback;
  async function copy(source) {
    const value = source.textContent;
    try {
      await navigator.clipboard.writeText(value);
      return true;
    } catch {
      const selection = getSelection();
      const range = document.createRange();
      range.selectNodeContents(source);
      selection.removeAllRanges();
      selection.addRange(range);
      try {
        if (document.execCommand('copy')) {
          selection.removeAllRanges();
          return true;
        }
      } catch {}
      return false;
    }
  }
  document.querySelectorAll('[data-copy]').forEach(button=>{
    let reset;
    button.addEventListener('click',async()=>{
      const copied = await copy($(button.dataset.copy));
      const feedback = $('feedback');
      feedback.textContent = copied?'Скопировано':'Выделено для копирования';
      feedback.classList.add('visible');
      clearTimeout(hideFeedback);
      hideFeedback = setTimeout(()=>feedback.classList.remove('visible'),1900);
      if (copied) {
        const icon = button.querySelector('use');
        icon.setAttribute('href','#done');
        clearTimeout(reset);
        reset = setTimeout(()=>icon.setAttribute('href','#copy'),1600);
      }
    });
  });

  // Quick start and entrance choreography
  const build = $('build');
  const commands = build.textContent.split('\n');
  build.replaceChildren();
  commands.forEach((command,index)=>{
    const line = document.createElement('span');
    line.textContent = command+(index===commands.length-1 ? '' : '\n');
    line.style.setProperty('--n', index);
    build.append(line);
  });
  const output = $('result');
  let typing;
  function showResult(force=false) {
    typing?.cancel();
    if (!force && reduce.matches) return;
    const count = [...output.textContent].length;
    typing = output.animate([{clipPath:'inset(0 100% 0 0)'},{clipPath:'inset(0)'}],{
      duration:count*73, easing:`steps(${count},end)`
    });
  }
  $('type-again').addEventListener('click',()=>showResult(true));
  const switches = document.querySelectorAll('[data-mode]');
  switches.forEach(button=>button.addEventListener('click',()=>{
    switches.forEach(el=>el.setAttribute('aria-pressed',button===el));
    const cpp = button.dataset.mode==='cpp';
    $('mode-info').innerHTML = cpp
      ? 'Флаг <code>-c</code> сохранит исходный код C++ в <code>out.cpp</code>.'
      : 'Флаг <code>-r</code> сразу выполнит программу.';
    $('command').textContent = '.\\lumenc.exe -f hello.lm '+(cpp?'-c':'-r');
    output.textContent = cpp?'hello.lm → out.cpp':'→ Привет, Lumen!';
    if (!reduce.matches) $('command').animate([{opacity:0,transform:'translateX(-8px)'},{opacity:1,transform:'none'}],{duration:420});
    showResult();
  }));
  const appear = new IntersectionObserver(entries=>{
    for (const entry of entries) {
      if (!entry.isIntersecting) continue;
      const el = entry.target;
      appear.unobserve(el);
      if (el===output) showResult();
      else if (el.classList.contains('glyph')) el.classList.add('drawn');
      else el.classList.remove('pending');
    }
  },{rootMargin:'0px 0px -5%'});
  document.querySelectorAll('.reveal').forEach(el=>{
    if (el.getBoundingClientRect().top>innerHeight && !reduce.matches) el.classList.add('pending');
    appear.observe(el);
  });
  document.querySelectorAll('.glyph').forEach(el => appear.observe(el));
  appear.observe(output);
})();
