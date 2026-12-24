// Homepage clips: silent loops that play while they are on screen. With Reduce Motion on nothing
// starts by itself, and a clip the visitor paused stays paused. The controls keep working as usual.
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
  }, { threshold: 0.6 });

  clips.forEach((clip) => {
    clip.addEventListener('pause', () => {
      if (!pausing.delete(clip)) stopped.add(clip);
    });
    clip.addEventListener('play', () => stopped.delete(clip));
    observer.observe(clip);
  });
  still.addEventListener('change', () => (still.matches ? clips.forEach(stop) : visible.forEach(start)));
})();
