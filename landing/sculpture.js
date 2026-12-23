(() => {
  'use strict';
  const canvas = document.getElementById('canvas');
  const ctx = canvas.getContext('2d');
  if (!ctx) return;
  const { sin, cos, PI, min, max } = Math;
  const motion = matchMedia('(prefers-reduced-motion: reduce)');
  const toggle = document.getElementById('art-play');
  const counter = document.getElementById('art-index');
  const shapes = [
    {
      title: 'Трилистник', a: .17, b: .17, c: .42, r: .8, twist: 2, roll: 0, depth: 1,
      path: t => [1.05*sin(t)+2*sin(2*t), 1.05*cos(t)-2*cos(2*t), -1.45*sin(3*t)]
    },
    {
      title: 'Бесконечность', a: .3, b: .25, c: -.34, r: .81, twist: 1, roll: 1, depth: .75,
      path: t => [2.4*sin(t), 1.25*sin(2*t), 1.35*cos(t)]
    },
    {
      title: 'Волна', a: .46, b: .29, c: -.39, r: .92, twist: 0, roll: 2, depth: .55,
      path: t => [1.9*cos(t), 1.7*sin(t), 1.35*sin(3*t)]
    }
  ];
  const tau = 2*PI;
  const slices = 200, threads = 188;
  const cells = slices * threads;
  const x = new Float32Array(cells), y = new Float32Array(cells);
  const z = new Float32Array(cells), tone = new Uint8ClampedArray(cells);
  const streak = Array.from({length: threads}, (_, j) =>
    .103 * (sin(j*3.61) + sin(j*2.35) + sin(j*.175)));
  const palette = Array.from({length: 256}, (_, index) => {
    const v = index / 255;
    const red = min(255, 66 + v*390);
    return [Math.round(red),Math.floor(6+v**2*121+v**8*48),Math.floor(9+v**6*31),255];
  });

  // Moving frames along the spine of the tube. Each strand winds around it.
  function unit(v) {
    const length = Math.hypot(...v);
    return v.map(n => n/length);
  }
  function frame(shape, i) {
    const t = i*tau/slices;
    const center = shape.path(t);
    const [tx, ty, tz] = unit(shape.path(t+.0001).map((v, j) => v-center[j]));
    const normal = unit([ty, -tx, 0]);
    const [nx, ny] = normal;
    const binormal = [-tz*ny, tz*nx, tx*ny-ty*nx];
    const c = cos(t*shape.roll), s = sin(t*shape.roll);
    const u = normal.map((v,j) => v*c + binormal[j]*s);
    const v = normal.map((v,j) => (binormal[j]*c - v*s)*shape.depth);
    return { t, center, u, v };
  }
  const colors = new Uint32Array(Uint8Array.from(palette.flat()).buffer);
  let buffer, pixels, depth;
  const cs = new Float32Array(threads), sn = new Float32Array(threads);
  let index = 0, time = 0, yaw = 0, pitch = 0, tiltX = 0, tiltY = 0;
  let aimX = 0, aimY = 0, pointer = null, lastX, lastY;
  let playing = !motion.matches, visible = false, raf = 0, last = 0;
  function paint() {
    const shape = shapes[index];
    shape.frames ??= Array.from({length:slices}, (_, i) => frame(shape,i));
    const a = shape.a + pitch + .11*sin(time*.45) + tiltY;
    const b = shape.b + yaw + .12*sin(time*.37) + tiltX;
    const c = shape.c + .16*sin(time*.32);
    const ca = cos(a), sa = sin(a), cb = cos(b), sb = sin(b), cc = cos(c), sc = sin(c);
    function rotate([x,y,z]) {
      const u = x*cb-z*sb, v = x*sb+z*cb, w = y*ca-v*sa;
      return [u*cc-w*sc,u*sc+w*cc,v*ca+y*sa];
    }
    for (let j=0; j<threads; j++) {
      const h = tau*j/threads + time*.2;
      const d = 1+.003*sin(j*3.84);
      cs[j] = d*cos(h);
      sn[j] = d*sin(h);
    }
    let left=20, top=20, right=-20, bottom=-20, k=0;
    for (const section of shape.frames) {
      const f = rotate(section.center), u = rotate(section.u), v = rotate(section.v);
      const radius = shape.r * (1+.125*cos(section.t*3 + time*.66));
      const ct = radius*cos(shape.twist*section.t), st = radius*sin(shape.twist*section.t);
      for (let j=0; j<threads; j++,k++) {
        const h = cs[j]*ct-sn[j]*st, w = cs[j]*st+sn[j]*ct;
        const dx = h*u[0]+w*v[0], dy = h*u[1]+w*v[1], dz = h*u[2]+w*v[2];
        x[k] = f[0]+dx;
        y[k] = f[1]+dy;
        z[k] = f[2]+dz;
        left=min(left,x[k]); right=max(right,x[k]);
        top=min(top,y[k]); bottom=max(bottom,y[k]);
        const light = (-dx*.33-dy*.84+dz*.45)/shape.r;
        tone[k] = 255*(((light+.5)*.51 + z[k]*.186 + streak[j])*.84+.03);
      }
    }

    const {width, height} = canvas;
    const scale = min(width/(right-left), height/(bottom-top))*.966;

    // Rasterise the fibres into a single high-resolution image. At a crossing
    // the nearest thread wins per pixel, including within a curved section.
    if (!buffer || buffer.width!==width || buffer.height!==height) {
      buffer = ctx.createImageData(width,height);
      pixels = new Uint32Array(buffer.data.buffer);
      depth = new Float32Array(pixels.length);
    }
    pixels.fill(0);
    depth.fill(-Infinity);
    const ox = (width-scale*(left+right))*.5;
    const oy = (height-scale*(top+bottom))*.5;
    const radius = width*.00149;
    for (let i=0; i<cells; i++) {
      const next = i+threads<cells ? i+threads : i+threads-cells;
      const x0 = ox+x[i]*scale, y0 = oy+y[i]*scale;
      const dx = (x[next]-x[i])*scale, dy = (y[next]-y[i])*scale;
      const horizontal = Math.abs(dx)>Math.abs(dy);
      const length = horizontal ? dx:dy;
      if (Math.abs(length)<.00001) continue;
      const major = horizontal ? x0:y0, minor = horizontal ? y0:x0;
      const slope = (horizontal ? dy:dx)/length;
      const half = radius*Math.sqrt(1+slope*slope);
      const step = horizontal?width:1, row = horizontal?1:width;
      const start = Math.ceil(major+min(0,length)-.47);
      const end = major+max(0,length)+.47;
      for (let j=start; j<=end; j++) {
        const d = j-major, f = min(1,max(0,d/length));
        const coord = minor+d*slope;
        const level = z[i]+(z[next]-z[i])*f;
        const color = colors[(tone[i]+(tone[next]-tone[i])*f)|0];
        let offset = j*row + Math.ceil(coord-half)*step;
        const last = j*row + Math.floor(coord+half)*step;
        for (;offset<=last;offset+=step) {
          if (level > depth[offset]) {
            depth[offset] = level;
            pixels[offset] = color;
          }
        }
      }
    }
    // A small box filter softens fine diagonals before the CSS downsample.
    const mask = 0xfcfcfcfc;
    for (let i=0; i<pixels.length-width-1; i++) {
      if (!pixels[i]) continue;
      pixels[i] = ((pixels[i]&mask)>>>2) + ((pixels[i+1]&mask)>>>2)
        + ((pixels[i+width]&mask)>>>2) + ((pixels[i+width+1]&mask)>>>2);
    }
    ctx.putImageData(buffer,0,0);
  }
  function tick(now) {
    raf = 0;
    if (!visible || document.hidden) { last = 0; return; }
    if (now-last >= 1000/30-1 || !playing || pointer !== null) {
      if (playing && pointer === null && last) time += min(now-last,80)*.001;
      last = now;
      tiltX += (aimX-tiltX)*.12;
      tiltY += (aimY-tiltY)*.12;
      paint();
    }
    if (playing) schedule();
  }
  function schedule() {
    if (!raf && visible && !document.hidden) raf = requestAnimationFrame(tick);
  }
  function setPlay(active) {
    playing = active;
    toggle.querySelector('use').setAttribute('href', active ? '#pause' : '#play');
    toggle.setAttribute('aria-label', active ? 'Приостановить движение' : 'Включить движение');
    last = 0;
    schedule();
  }
  function change(delta) {
    index = (index+delta+shapes.length)%shapes.length;
    time = yaw = pitch = tiltX = tiltY = aimX = aimY = 0;
    counter.firstChild.data = '0'+(index+1)+' ';
    canvas.setAttribute('aria-label', shapes[index].title + ' из оранжевых нитей. Потяните, чтобы повернуть фигуру.');
    if (delta && !motion.matches) canvas.animate([
      {opacity:0,transform:'scale(.72) rotate('+delta*18+'deg)',filter:'blur(8px)'},
      {opacity:1,transform:'scale(1) rotate(0)',filter:'blur(0px)'}
    ],{duration:570,easing:'cubic-bezier(.16,.84,.18,1)'});
    schedule();
  }
  canvas.addEventListener('pointerdown', e => {
    if (!e.isPrimary || e.button !== 0) return;
    pointer = e.pointerId;
    canvas.setPointerCapture(pointer);
    lastX = e.clientX; lastY = e.clientY;
  });
  canvas.addEventListener('pointermove', e => {
    if (pointer === e.pointerId) {
      yaw += (e.clientX-lastX)*.009;
      pitch -= (e.clientY-lastY)*.009;
      lastX = e.clientX; lastY = e.clientY;
      schedule();
    } else if (playing && e.pointerType === 'mouse') {
      aimX = (e.offsetX/canvas.clientWidth-.5)*.39;
      aimY = (.5-e.offsetY/canvas.clientHeight)*.39;
    }
  });
  canvas.addEventListener('lostpointercapture', () => { pointer=null; });
  canvas.addEventListener('pointerleave', () => { aimX=aimY=0; });
  toggle.addEventListener('click', () => setPlay(!playing));
  document.getElementById('art-next').addEventListener('click', () => change(1));
  document.getElementById('art-back').addEventListener('click', () => change(-1));
  motion.addEventListener('change', () => setPlay(!motion.matches));
  new ResizeObserver(() => {
    if (!canvas.clientWidth || !canvas.clientHeight) return;
    const ratio = min(3, 1450/canvas.clientWidth);
    canvas.width = Math.round(canvas.clientWidth*ratio);
    canvas.height = Math.round(canvas.clientHeight*ratio);
    schedule();
  }).observe(canvas);
  new IntersectionObserver(([entry]) => {
    visible = entry.isIntersecting;
    schedule();
  }).observe(canvas);
  document.addEventListener('visibilitychange', schedule);
  setPlay(playing);
  change(0);
})();
