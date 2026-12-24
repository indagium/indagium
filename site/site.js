// The menu on small screens, and the homepage's download button for the visitor's system.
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
    button.textContent = 'Email yourself the download link';
    button.href = `mailto:?subject=Indagium&body=${encodeURIComponent('https://indagium.com/#download')}`;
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
