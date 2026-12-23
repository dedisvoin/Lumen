(() => {
  'use strict';
  const $ = id => document.getElementById(id);
  const reduce = matchMedia('(prefers-reduced-motion: reduce)');
  // Each step points to a source line. A scene receives the fractional step
  // so dragging the timeline and playing it produce exactly the same state.
  const demos = [
    {
      name: 'Типизация', file: 'types.lm', draw: types,
      code: `let x = 42;
echo typeof(x);
x = "Lumen";
echo typeof(x);`,
      description: 'Без явного типа переменная может хранить сначала число, затем строку. Функция typeof показывает тип текущего значения.',
      steps: [
        [1,'Переменная x хранит число 42.'],
        [2,'typeof возвращает i64 — целое число.'],
        [3,'Строка «Lumen» заменяет число.'],
        [4,'Теперь typeof возвращает str.']
      ]
    },
    {
      name: 'Обобщения', file: 'generic.lm', draw: generic,
      code: `fn id[T](x: T) -> T : ret x;

echo id(7);
echo id("Hi");`,
      description: 'Параметр T связывает тип аргумента с типом результата. Для обоих вызовов достаточно одного определения функции.',
      steps: [
        [1,'Функция id возвращает свой аргумент.'],
        [3,'Для числа 7 параметр T равен i64.'],
        [4,'Для строки «Hi» параметр T равен str.']
      ]
    },
    {
      name: 'Ссылки', file: 'reference.lm', draw: reference,
      code: `let n = 10;
ref let alias = n;
alias = 42;
echo n;`,
      description: 'Ссылка даёт второе имя той же переменной. Можно менять данные через это имя и сразу видеть результат в исходной переменной.',
      steps: [
        [1,'Переменная n получает значение 10.'],
        [2,'Ссылка alias указывает на ту же ячейку.'],
        [3,'Запись через alias меняет значение на 42.'],
        [4,'Читаем n и получаем 42.']
      ]
    },
    {
      name: 'Макросы', file: 'macro.lm', draw: macro,
      code: `#counter I = 0;
#while (I < 3) {
    echo I;
    #inc I;
}`,
      description: 'Препроцессор разворачивает #while в три команды echo. Во время выполнения остаётся вывести числа 0, 1 и 2.',
      steps: [
        [1,'Счётчик I начинается с нуля.'],
        ...[0,1,2].flatMap(i => [
          [2, `Условие ${i} < 3 выполняется.`],
          [3, `Вставляем команду echo ${i};`],
          [4, `Увеличиваем I до ${i+1}.`]
        ]),
        [2,'При I = 3 выход из цикла. Код готов.']
      ]
    },
    {
      name: 'Массивы', file: 'array.lm', draw: array,
      code: `let a = {1, 2, 3};
append a, 4;
a[1] = 5;
del a, 0;
echo a;`,
      description: 'Массив растёт при добавлении элементов. Индексы начинаются с нуля, а при удалении оставшиеся элементы сдвигаются влево.',
      steps: [
        [1,'Создаём массив из трёх чисел.'],
        [2,'append добавляет четвёртое число.'],
        [3,'Записываем 5 по индексу 1.'],
        [4,'del удаляет первый элемент.'],
        [5,'В массиве остаются {5, 3, 4}.']
      ]
    },
    {
      name: 'Значение null', file: 'nullable.lm', draw: nullable,
      code: `let x: ?i64 = null;
echo x ?? 7;
x = 42;
echo x ?? 7;`,
      description: 'Тип ?i64 допускает отсутствие числа. Оператор ?? подставляет запасное значение, только когда слева стоит null.',
      steps: [
        [1,'В x пока нет числа.'],
        [2,'Берём запасное значение 7.'],
        [3,'Теперь x хранит число 42.'],
        [4,'Оператор ?? возвращает само число 42.']
      ]
    }
  ];

  const orange = '#ff7846', green = '#aadfc6', white = '#fffaf0', grey = '#b7b7b5';
  function smooth(t) {
    t = Math.min(1,Math.max(0,t));
    return t*t*(3-2*t);
  }
  const move = (t,start,duration=.6) => smooth((t-start)/duration);
  const position = (x,y) => `translate(${x} ${y})`;

  // SVG coordinates stay in the same 520 × 280 space at every breakpoint.
  function node(parent, name, attrs={}, text) {
    const el = document.createElementNS('http://www.w3.org/2000/svg',name);
    set(el,attrs);
    if (text !== undefined) el.textContent = text;
    parent.append(el);
    return el;
  }
  function set(el, attrs) {
    for (const [k,v] of Object.entries(attrs)) el.setAttribute(k,v);
  }
  function label(parent,x,y,text,size=18,fill=white) {
    return node(parent,'text',{x,y,fill,'font-size':size,'text-anchor':'middle',dy:'.34em'},text);
  }
  function box(parent,x,y,w,h,stroke=orange,r=15,fill='#252321') {
    return node(parent,'rect',{x:x-w/2,y:y-h/2,width:w,height:h,rx:r,fill,stroke,'stroke-width':1.6});
  }
  function wire(parent,d,stroke=orange,width=2) {
    return node(parent,'path',{d,fill:'none',stroke,'stroke-width':width,'stroke-linecap':'round',pathLength:1});
  }
  function trail(parent,d,color) {
    wire(parent,d,'#494744');
    const line = wire(parent,d,color,3);
    const length = line.getTotalLength();
    const dot = node(parent,'g');
    node(dot,'circle',{r:12,fill:color,opacity:.23});
    node(dot,'circle',{r:5,fill:color});
    return p => {
      const pt = line.getPointAtLength(length*p);
      set(line,{'stroke-dasharray':`${p} 2`,opacity:p>0 ? 1:0});
      set(dot,{transform:position(pt.x,pt.y),opacity:p>0 && p<1 ? 1:0});
    };
  }
  function rings(parent,cx,cy,rx,ry,count=13,color=orange) {
    const group = node(parent,'g',{stroke:color,fill:'none','stroke-width':1.25});
    for (let i=0; i<count; i++) {
      node(group,'ellipse',{cx,cy,rx,ry,transform:`rotate(${180*i/count} ${cx} ${cy})`});
    }
    return group;
  }
  function types(svg) {
    const coil = rings(svg,260,140,126,78,22);
    const card = node(svg,'g');
    box(card,260,140,206,132,'#765440',30,'#201e1d');
    label(card,260,100,'x',19,grey);
    const value = label(card,260,140,'42',32);
    const kind = label(card,260,181,'i64',18,orange);
    return t => {
      const swap = move(t,2,.66);
      const isText = swap >= .5;
      const color = isText ? green : orange;
      set(coil,{transform:`rotate(${t*18+swap*55} 260 140)`,stroke:color});
      set(card,{transform:position(0,Math.sin(t*3)*3)});
      value.textContent = isText ? '"Lumen"' : '42';
      set(value,{opacity:Math.abs(1-2*swap),y:140+22*Math.sin(swap*2*Math.PI)});
      kind.textContent = isText ? 'str' : 'i64';
      set(kind,{fill:color,opacity:move(t,1,.4)*(1-move(t,2,.2))+move(t,3,.4)});
    };
  }
  function generic(svg) {
    const left = trail(svg,'M80 140H260',orange);
    const right = trail(svg,'M260 140H440',green);
    const middle = node(svg,'g');
    for (let i=0;i<10;i++) box(middle,260,140,110+i*6,110+i*6,'#ed5f2b',18+i*2,'none');
    box(svg,260,140,110,110,'#ffb17d',18);
    const id = label(svg,260,140,'id[T]',21);
    label(svg,65,84,'x',17,grey);
    label(svg,455,84,'ret',17,grey);
    box(svg,65,140,92,60,orange);
    box(svg,455,140,92,60,green);
    const arg = label(svg,65,140,'',24);
    const out = label(svg,455,140,'',24,green);
    return t => {
      const second = t>=2;
      const progress = t<1 ? 0 : t-(second?2:1);
      const v = second ? '"Hi"' : '7';
      const passing = move(progress,.21,.23)-move(progress,.62,.32);
      left(move(progress,0,.4));
      right(move(progress,.38,.43));
      arg.textContent = t<1 ? 'x' : v;
      out.textContent = t<1 ? 'T' : v;
      id.textContent = t<1 ? 'id[T]' : second ? 'id[str]' : 'id[i64]';
      set(middle,{transform:`rotate(${45+passing*45} 260 140)`});
      set(out,{opacity:t<1?.5:move(progress,.7,.15)});
    };
  }
  function reference(svg) {
    const a = trail(svg,'M136 77H198C260 77 218 140 287 140H330',orange);
    const branch = node(svg,'g');
    const b = trail(branch,'M136 203H198C260 203 218 140 287 140H330',green);
    const read = node(svg,'g');
    const track = trail(read,'M330 140H287C218 140 260 77 198 77H136',white);
    const names = [node(svg,'g'),node(svg,'g')];
    names.forEach((g,i) => {
      box(g,90,77+i*126,114,60,i?green:orange);
      label(g,90,77+i*126,i?'alias':'n',21,i?green:orange);
    });
    const target = node(svg,'g');
    for (let i=8;i>=0;i--) box(target,381+i*3,146-i*3,128,112,orange,22);
    const value = label(target,381,146,'10',44);
    return t => {
      set(branch,{opacity:move(t,1,.25)});
      set(read,{opacity:move(t,3,.1)});
      track(move(t,3,.62));
      a(move(t,0,.55));
      b(move(t,1,.65));
      const send = move(t,2,.6);
      set(names[1],{opacity:move(t,1,.24),transform:position(Math.sin(send*Math.PI)*18,0)});
      value.textContent = send < .68 ? '10':'42';
      set(target,{transform:position(0,-14*Math.sin(Math.PI*move(t,2.38,.55)))});
      set(value,{fill:send < .68 ? white:green});
    };
  }
  function macro(svg) {
    const ring = node(svg,'g');
    for (let i=0; i<36; i++) {
      const tick = wire(ring,'M122 49V66',i%3===0?orange:'#a44926',3);
      set(tick,{transform:`rotate(${i*10} 122 140)`});
    }
    const counter = label(svg,122,140,'I = 0',23);
    const sheets = [0,1,2].map(i=>{
      const g = node(svg,'g');
      box(g,370,140,200,58,orange,12);
      label(g,370,140,`echo ${i};`,21);
      return g;
    });
    return t => {
      const count = Math.min(3,Math.floor(t/3));
      const angle = count+move(t,count*3+2.55,.45);
      counter.textContent = `I = ${count}`;
      set(ring,{transform:`rotate(${angle*90} 122 140)`});
      sheets.forEach((g,i) => {
        const s = move(t,i*3+2,.85);
        set(g,{opacity:s,transform:`translate(${-146*(1-s)} ${(i-1)*74*s}) rotate(${-16*(1-s)} 370 140)`});
      });
    };
  }
  function array(svg) {
    const bars = [1,2,3,4].map(() => {
      const group = node(svg,'g');
      const body = box(group,0,0,76,10,'none',12,'url(#heat)');
      const number = label(group,0,0,'',23,'#181614');
      const index = label(group,0,245,'',17,grey);
      return {group,body,number,index};
    });
    return t => {
      const add = move(t,1), edit = move(t,2), remove = move(t,3.2);
      bars.forEach(({group,body,number,index},i) => {
        const k = i===3 ? add : move(t+.19,i*.12,.56);
        const value = i===1 ? 2+3*edit : i+1;
        const h = Math.round((23+33*value)*k);
        const x = 260+(i-1)*103-51.5*(add+remove);
        set(group,{transform:position(x,i===0 ? -move(t,3)*55:0),opacity:i===0 ? 1-move(t,3,.35):k});
        set(body,{y:216-h,height:h,fill:i===1&&t>=2?'url(#mint)':'url(#heat)'});
        set(number,{y:216-h+26});
        number.textContent = i===1 && edit>.49?'5':String(i+1);
        index.textContent = `[${i-(remove>.5?1:0)}]`;
      });
    };
  }
  function nullable(svg) {
    const upper = trail(svg,'M82 140C170 140 132 64 218 64H288C365 64 342 140 425 140',green);
    const lower = trail(svg,'M82 140C170 140 132 216 218 216H288C365 216 342 140 425 140',orange);
    label(svg,260,140,'??',32);
    box(svg,72,140,104,72,'#84817d');
    const input = label(svg,72,140,'null',24);
    box(svg,260,64,100,54,green);
    label(svg,260,64,'x',20,green);
    box(svg,260,216,100,54,orange);
    label(svg,260,216,'7',20,orange);
    const out = rings(svg,437,140,66,47,10);
    node(svg,'circle',{cx:437,cy:140,r:46,fill:'#201f1e'});
    const result = label(svg,437,140,'',28);
    return t => {
      const hasValue = t>=2;
      const p = hasValue ? move(t,3,.78) : move(t,1,.78);
      input.textContent = hasValue ? '42' : 'null';
      upper(hasValue?p:0);
      lower(hasValue?0:p);
      set(out,{transform:`rotate(${100*p} 437 140)`,stroke:hasValue?green:orange});
      result.textContent = p>.91 ? (hasValue?'42':'7'):'…';
    };
  }

  const tabs = $('tabs'), lab = $('lab'), panel = $('scene');
  const program = $('program'), play = $('demo-play'), timeline = $('timeline');
  let active, demo, draw, positionMs, duration, currentStep, playing;
  let visible = false, previousTime = null, frame = 0;

  const highlight = (source) => {
    const tokens = /("[^"]*"|#\w+|\b(?:echo|fn|let|ref|ret|append|del|null|typeof|i64|T)\b|\d+)/g;
    const tokensByLine = source.split('\n');
    program.replaceChildren();
    tokensByLine.forEach((text,i) => {
      const row = document.createElement('span');
      row.className = 'line';
      row.dataset.number = i+1;
      text.split(tokens).forEach((part,index) => {
        if (index%2===0) row.append(part);
        else {
          const type = part[0]==='"' ? 'string' : /^\d/.test(part) ? 'number' :
            /^(T|typeof|i64)$/.test(part) ? 'type' : 'keyword';
          const token = document.createElement('span');
          token.className = type;
          token.textContent = part;
          row.append(token);
        }
      });
      if (i<tokensByLine.length-1) row.append('\n');
      program.append(row);
    });
  };
  function render() {
    const fraction = positionMs/duration;
    const t = fraction*demo.steps.length;
    const i = Math.min(demo.steps.length-1,Math.floor(t));
    if (currentStep !== i) {
      currentStep = i;
      const [line, note] = demo.steps[i];
      program.querySelector('.active')?.classList.remove('active');
      program.children[line-1].classList.add('active');
      $('caption').textContent = note;
      $('step').textContent = [i+1,demo.steps.length].map(n=>String(n).padStart(2,'0')).join(' / ');
      timeline.setAttribute('aria-valuetext',`Шаг ${i+1} из ${demo.steps.length}. ${note}`);
      if (!reduce.matches) $('caption').animate([{transform:'translateY(6px)',opacity:.25}, {transform:'none',opacity:1}],{duration:245});
    }
    timeline.value = Math.round(fraction*1000);
    timeline.style.setProperty('--progress',fraction*100+'%');
    draw(t);
  }
  function queue() {
    if (playing && visible && !document.hidden && !frame) frame = requestAnimationFrame(tick);
  }
  function tick(now) {
    frame = 0;
    if (!playing || !visible || document.hidden) return;
    if (previousTime !== null) positionMs = Math.min(duration,positionMs+Math.min(now-previousTime,90));
    previousTime = now;
    render();
    if (positionMs===duration) setPlay(false);
    else queue();
  }
  function setPlay(state) {
    previousTime = null;
    playing = state;
    play.querySelector('use').setAttribute('href',state?'#pause':'#play');
    play.setAttribute('aria-label',state?'Пауза':'Воспроизвести пример');
    queue();
  }
  function select(index) {
    active = index;
    demo = demos[index];
    duration = demo.steps.length * (demo.steps.length>6 ? 1050 : 2100);
    positionMs = reduce.matches ? duration : 0;
    currentStep = -1;
    [...tabs.children].forEach((tab,i)=>{
      tab.setAttribute('aria-selected',i===active);
      tab.tabIndex = i===active?0:-1;
    });
    lab.setAttribute('aria-labelledby',tabs.children[index].id);
    $('filename').textContent = demo.file;
    $('description').textContent = demo.description;
    highlight(demo.code);
    panel.replaceChildren();
    const svg = node(panel,'svg',{viewBox:'0 0 520 280'});
    if (demo.draw===array) {
      const defs = node(svg,'defs');
      for (const [id,from,to] of [['heat','#ffb46f','#ff5625'],['mint','#d3ffdd','#69c9ae']]) {
        const g = node(defs,'linearGradient',{id,x1:'0%',x2:'0%',y1:'0%',y2:'100%'});
        node(g,'stop',{offset:'0%','stop-color':from});
        node(g,'stop',{offset:'100%','stop-color':to});
      }
    }
    draw = demo.draw(svg);
    render();
    setPlay(!reduce.matches);
    if (!reduce.matches) {
      [panel,...program.children].forEach((el,i) => el.animate([
        {opacity:.05,transform:'translateY(13px)'},{opacity:1,transform:'none'}
      ],{duration:420, delay:i*44, fill:'backwards', easing:'cubic-bezier(.15,.83,.25,1)'}));
    }
  }
  demos.forEach(({name},index) => {
    const button = document.createElement('button');
    button.setAttribute('role','tab');
    button.setAttribute('aria-controls','lab');
    button.id = 'example-'+index;
    button.textContent = name;
    button.addEventListener('click',()=>select(index));
    tabs.append(button);
  });
  tabs.addEventListener('keydown',e => {
    const n = demos.length;
    const target = {ArrowLeft:(active+n-1)%n, ArrowRight:(active+1)%n, Home:0, End:n-1}[e.key];
    if (target===undefined) return;
    e.preventDefault();
    select(target);
    tabs.children[target].focus();
  });
  document.querySelectorAll('[data-example]').forEach(a => {
    a.addEventListener('click',()=>select(Number(a.dataset.example)));
  });
  $('next-example').addEventListener('click',()=>{
    select((active+1)%demos.length);
    if (tabs.getBoundingClientRect().top < 0) tabs.scrollIntoView({block:'start'});
  });
  play.addEventListener('click',()=>{
    if (positionMs===duration) positionMs=0;
    setPlay(!playing);
  });
  $('replay').addEventListener('click',()=>{ positionMs=0; render(); setPlay(true); });
  timeline.addEventListener('input',()=>{
    setPlay(false);
    positionMs = duration * timeline.valueAsNumber/1000;
    render();
  });
  new IntersectionObserver(([entry])=>{
    visible = entry.intersectionRatio>=.28;
    previousTime = null;
    queue();
  },{threshold:.28}).observe(lab);
  document.addEventListener('visibilitychange',()=>{ previousTime = null; queue(); });
  reduce.addEventListener('change',()=>select(active));
  select(0);
})();
