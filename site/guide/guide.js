// The user guide's side panel: marks the section being read, searches the whole text, and opens the
// folded details that hold a match. Also a pause button for the moving pictures.
(() => {
  const guide = document.querySelector('.guide');
  const contents = guide.querySelector('.guide-contents');
  const search = document.getElementById('guide-search');
  const none = guide.querySelector('.guide-none');
  const opener = guide.querySelector('.guide-open');
  const panel = document.getElementById('guide-panel');
  document.documentElement.classList.add('js');

  const sections = [...contents.querySelectorAll('a')].map((link) => ({
    link,
    heading: document.getElementById(link.hash.slice(1)),
    parts: [],
  }));
  const byHeading = new Map(sections.map((section) => [section.heading, section]));
  let last = null;
  for (const node of guide.querySelector('.guide-text').children) {
    last = byHeading.get(node) ?? last;
    last?.parts.push(node);
  }
  sections.forEach((section) => {
    section.text = section.parts.map((part) => part.textContent).join(' ').toLowerCase();
  });

  const mark = (link, name) => {
    contents.querySelectorAll(`.${name}`).forEach((item) => item.classList.remove(name));
    addTo(link, name);
  };
  const addTo = (link, name) => {
    for (let item = link.closest('li'); item; item = item.parentElement.closest('li')) item.classList.add(name);
  };

  let current = null;
  const follow = () => {
    const line = parseFloat(getComputedStyle(document.documentElement).scrollPaddingTop) + 40;
    let low = 0;
    let high = sections.length - 1;
    while (low < high) {
      const middle = Math.ceil((low + high) / 2);
      if (sections[middle].heading.getBoundingClientRect().top <= line) low = middle;
      else high = middle - 1;
    }
    const { link } = sections[low];
    if (link === current) return;
    current?.removeAttribute('aria-current');
    current = link;
    link.setAttribute('aria-current', 'location');
    mark(link, 'open');
    const box = contents.getBoundingClientRect();
    const place = link.getBoundingClientRect();
    if (place.top < box.top || place.bottom > box.bottom) contents.scrollTop += place.top - box.top - box.height / 3;
  };
  let waiting = false;
  const soon = () => {
    if (waiting) return;
    waiting = true;
    requestAnimationFrame(() => {
      waiting = false;
      follow();
    });
  };
  addEventListener('scroll', soon, { passive: true });
  addEventListener('resize', soon);
  follow();

  const words = () => search.value.toLowerCase().split(/\s+/).filter(Boolean);
  search.addEventListener('input', () => {
    const wanted = words();
    contents.classList.toggle('searching', wanted.length > 0);
    contents.querySelectorAll('.hit').forEach((item) => item.classList.remove('hit'));
    const hits = wanted.length ? sections.filter(({ text }) => wanted.every((word) => text.includes(word))) : [];
    hits.forEach(({ link }) => addTo(link, 'hit'));
    none.textContent = wanted.length && !hits.length ? 'Nothing found.' : '';
  });

  document.getElementById('guide-details').addEventListener('change', (e) => {
    guide.querySelectorAll('.guide-text details').forEach((details) => { details.open = e.target.checked; });
  });

  const show = (open) => {
    guide.classList.toggle('panel-open', open);
    opener.setAttribute('aria-expanded', String(open));
  };
  opener.addEventListener('click', () => {
    show(true);
    contents.scrollTop = Math.max(0, current.offsetTop - contents.offsetTop - contents.clientHeight / 3);
    search.focus({ preventScroll: true });
  });
  document.addEventListener('click', (e) => {
    if (guide.classList.contains('panel-open') && !panel.contains(e.target) && e.target !== opener) show(false);
  });
  document.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape' || !guide.classList.contains('panel-open')) return;
    show(false);
    opener.focus();
  });
  contents.addEventListener('click', (e) => {
    const link = e.target.closest('a');
    if (!link) return;
    show(false);
    const wanted = words();
    if (!wanted.length) return;
    sections.find((section) => section.link === link).parts.forEach((part) => {
      const text = part.textContent.toLowerCase();
      if (part.tagName === 'DETAILS' && wanted.some((word) => text.includes(word))) part.open = true;
    });
  });

  // An animated picture can't be paused, so its first frame stands in for it. With Reduce Motion on it starts paused.
  const still = matchMedia('(prefers-reduced-motion: reduce)').matches;
  guide.querySelectorAll('figure img[data-animated]').forEach((picture) => {
    const button = document.createElement('button');
    const frame = document.createElement('canvas');
    frame.width = Number(picture.getAttribute('width'));
    frame.height = Number(picture.getAttribute('height'));
    frame.setAttribute('role', 'img');
    frame.setAttribute('aria-label', picture.alt);
    button.type = 'button';
    button.className = 'guide-pause';
    const pause = (paused) => {
      if (paused) frame.getContext('2d').drawImage(picture, 0, 0, frame.width, frame.height);
      frame.hidden = !paused;
      picture.hidden = paused;
      frame.style.display = paused ? '' : 'none';
      picture.style.display = paused ? 'none' : '';
      button.setAttribute('aria-label', `${paused ? 'Play' : 'Pause'} the picture`);
      button.innerHTML = `<svg width="16" height="16" viewBox="0 0 16 16" aria-hidden="true" fill="currentColor">${
        paused ? '<path d="M4.5 2.5v11l9-5.5z"/>' : '<path d="M4 3h2.6v10H4zM9.4 3H12v10H9.4z"/>'
      }</svg>`;
    };
    button.addEventListener('click', () => pause(!picture.hidden));
    picture.after(frame, button);
    pause(false);
    if (!still) return;
    if (picture.complete && picture.naturalWidth) pause(true);
    else picture.addEventListener('load', () => pause(true), { once: true });
  });
})();
