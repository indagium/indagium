// The menu on small screens, the homepage's theme switcher, and its download button for the visitor's system.
(() => {
  const header = document.querySelector('.site-header');
  const toggle = header?.querySelector('.menu-toggle');
  if (toggle) {
    const show = (open) => {
      header.classList.toggle('menu-open', open);
      toggle.setAttribute('aria-expanded', String(open));
    };
    toggle.addEventListener('click', () => show(!header.classList.contains('menu-open')));
    header.querySelector('nav').addEventListener('click', (e) => {
      if (e.target.closest('a')) show(false);
    });
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && header.classList.contains('menu-open')) {
        show(false);
        toggle.focus();
      }
    });
  }

  // One picture per theme, fetched when it is asked for; the old one stays until the new one is ready.
  const themes = document.querySelector('.theme-list');
  if (themes) {
    const picture = document.querySelector('.theme-view img');
    const caption = document.querySelector('.theme-view figcaption span');
    const alt = picture.alt;
    let wanted = null;
    themes.hidden = false;
    // On a phone the themes are one row that scrolls sideways: start at the one that is shown.
    const shown = themes.querySelector('[aria-pressed="true"]');
    themes.scrollLeft = shown.offsetLeft - themes.offsetLeft - (themes.clientWidth - shown.offsetWidth) / 2;
    themes.addEventListener('click', (e) => {
      const chosen = e.target.closest('button');
      if (!chosen) return;
      wanted = chosen;
      themes.querySelectorAll('button').forEach((b) => b.setAttribute('aria-pressed', String(b === chosen)));
      const next = new Image();
      next.onload = () => {
        if (wanted !== chosen) return;
        const name = chosen.textContent.trim();
        picture.src = next.src;
        picture.alt = alt.replace('Tokyo Night', name);
        picture.setAttribute('aria-label', `${picture.alt} (open larger)`);
        caption.textContent = name;
      };
      next.src = `/assets/media/posters/theme-${chosen.dataset.theme}.webp`;
    });
  }

  const button = document.getElementById('get-app');
  const note = document.getElementById('get-app-note');
  if (!button || !note) return;
  const agent = navigator.userAgent;
  const version = document.getElementById('download-title').textContent.match(/\d+(\.\d+)+/)[0];
  // An iPad calls itself a Mac, and Android calls itself Linux.
  const mobile = /Android|iPhone|iPad|Mobile/.test(agent) || (/Mac/.test(agent) && navigator.maxTouchPoints > 1);
  const rest = (text) => {
    const link = document.createElement('a');
    link.className = 'inline-link';
    link.href = '#download';
    link.textContent = text;
    note.append(' ', link);
  };
  if (mobile) {
    // The app runs on computers only, so a phone sends the link there: by its Share menu, or by email without one.
    const url = 'https://indagium.com/#download';
    button.textContent = 'Send the link to your computer';
    button.href = `mailto:?subject=Indagium&body=${encodeURIComponent(url)}`;
    button.addEventListener('click', (event) => {
      if (!navigator.share) return;
      event.preventDefault();
      navigator.share({ title: 'Indagium', url }).catch((error) => {
        // AbortError: the visitor closed the menu.
        if (error.name !== 'AbortError') location.href = button.href;
      });
    });
  } else if (/Mac/.test(agent)) {
    button.textContent = 'Download for Mac';
    note.textContent = `Version ${version} for Apple Silicon.`;
    rest('Windows and Linux');
  } else if (/Windows/.test(agent)) {
    button.textContent = 'Download for Windows';
    note.textContent = `Version ${version}.`;
    rest('Mac and Linux');
  } else if (/Linux|X11/.test(agent)) {
    button.textContent = 'Download for Linux';
    note.textContent = `Version ${version} as .deb, AppImage or Flatpak.`;
    rest('Mac and Windows');
  }
})();
