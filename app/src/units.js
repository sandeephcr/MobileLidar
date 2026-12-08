// Display-units setting (metres or centimetres), remembered across app restarts.
// Only affects what's shown on screen — saved files always stay in metres.
import { useEffect, useState } from 'react';
import AsyncStorage from '@react-native-async-storage/async-storage';

const KEY = 'polecheck.units';
let current = 'm';
const listeners = new Set();

AsyncStorage.getItem(KEY)
  .then((v) => {
    if (v === 'm' || v === 'cm') {
      current = v;
      listeners.forEach((l) => l(v));
    }
  })
  .catch(() => {});

export function setUnits(u) {
  current = u;
  listeners.forEach((l) => l(u));
  AsyncStorage.setItem(KEY, u).catch(() => {});
}

/** Returns [units, setUnits]; every screen using it updates together. */
export function useUnits() {
  const [u, setU] = useState(current);
  useEffect(() => {
    listeners.add(setU);
    setU(current);
    return () => listeners.delete(setU);
  }, []);
  return [u, setUnits];
}

/** Formats a length given in metres: "2.34 m" or "234.0 cm". */
export const fmtLen = (metres, units, withUnit = true) => {
  if (metres == null || Number.isNaN(metres)) return '—';
  const s = units === 'cm' ? (metres * 100).toFixed(1) : metres.toFixed(2);
  return withUnit ? `${s} ${units}` : s;
};
