// Homepage clips: silent loops that play while they are on screen. With Reduce Motion on nothing
// starts by itself, and a clip the visitor paused stays paused. A small button under each clip replaces
// the browser's controls; without this script the controls stay.
(() => {
  const clips = document.querySelectorAll('main video[loop]');
  const still = matchMedia('(prefers-reduced-motion: reduce)');
  if (!clips.length || !('IntersectionObserver' in window)) return;

  const visible = new Set();
  const stopped = new WeakSet();
  const pausing = new WeakSet();

  const start = (clip) => {
    if (!still.matches && !stopped.has(clip)) clip.play().catch(() => {});
  };
  const stop = (clip) => {
    if (clip.paused) return;
    pausing.add(clip);
    clip.pause();
  };

  const observer = new IntersectionObserver((entries) => {
    entries.forEach(({ target, isIntersecting }) => {
      if (isIntersecting) {
        visible.add(target);
        start(target);
      } else {
        visible.delete(target);
        stop(target);
      }
    });
  }, { threshold: 0.35 });

  const icon = (paused) =>
    `<svg width="16" height="16" viewBox="0 0 16 16" aria-hidden="true" fill="currentColor">${
      paused ? '<path d="M4.5 2.5v11l9-5.5z"/>' : '<path d="M4 3h2.6v10H4zM9.4 3H12v10H9.4z"/>'
    }</svg>`;

  clips.forEach((clip) => {
    const button = clip.closest('figure')?.querySelector('.clip-toggle');
    if (button) {
      const label = clip.getAttribute('aria-label');
      const draw = () => {
        button.innerHTML = icon(clip.paused);
        button.setAttribute('aria-label', `${clip.paused ? 'Play' : 'Pause'} the clip: ${label}`);
      };
      button.addEventListener('click', () => (clip.paused ? clip.play().catch(() => {}) : clip.pause()));
      clip.addEventListener('play', draw);
      clip.addEventListener('pause', draw);
      clip.controls = false;
      button.hidden = false;
      draw();
    }
    clip.addEventListener('pause', () => {
      if (!pausing.delete(clip)) stopped.add(clip);
    });
    clip.addEventListener('play', () => stopped.delete(clip));
    observer.observe(clip);
  });
  still.addEventListener('change', () => (still.matches ? clips.forEach(stop) : visible.forEach(start)));
})();
