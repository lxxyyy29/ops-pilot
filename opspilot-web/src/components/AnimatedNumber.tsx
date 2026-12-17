import { useEffect, useRef, useState } from 'react';

function prefersReducedMotion(): boolean {
  return (
    typeof window !== 'undefined' &&
    typeof window.matchMedia === 'function' &&
    window.matchMedia('(prefers-reduced-motion: reduce)').matches
  );
}

interface AnimatedNumberProps {
  value: number;
  duration?: number;
  className?: string;
}

/**
 * Tabular count-up number. Tweens from the previous displayed value to the new
 * target with an ease-out curve, so live telemetry feels alive without layout jitter.
 * Honors prefers-reduced-motion by snapping straight to the target.
 */
export function AnimatedNumber({ value, duration = 560, className }: AnimatedNumberProps) {
  const [display, setDisplay] = useState<number>(() => (prefersReducedMotion() ? value : 0));
  const currentRef = useRef<number>(display);

  useEffect(() => {
    if (prefersReducedMotion()) {
      currentRef.current = value;
      setDisplay(value);
      return;
    }
    const from = currentRef.current;
    const delta = value - from;
    if (delta === 0) return;

    let rafId = 0;
    const startedAt = performance.now();
    const tick = (now: number) => {
      const t = Math.min(1, (now - startedAt) / duration);
      const eased = 1 - Math.pow(1 - t, 3);
      const next = from + delta * eased;
      currentRef.current = next;
      setDisplay(next);
      if (t < 1) {
        rafId = requestAnimationFrame(tick);
      } else {
        currentRef.current = value;
        setDisplay(value);
      }
    };
    rafId = requestAnimationFrame(tick);
    return () => cancelAnimationFrame(rafId);
  }, [value, duration]);

  const decimals = Number.isInteger(value)
    ? 0
    : Math.min(2, (String(value).split('.')[1] || '').length);

  return <span className={className}>{display.toFixed(decimals)}</span>;
}