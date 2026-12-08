import { useEffect, useRef, useState } from 'react';
import { PermissionsAndroid, Platform } from 'react-native';
import Geolocation from '@react-native-community/geolocation';
import NativeGravity from '../specs/NativeGravity';
import { deviceAngles } from './lib/tilt';

/**
 * Smoothed gravity vector from the native gravity sensor (GravityModule.kt).
 * `gravityRef.current` updates at ~20 Hz for snapshotting at shutter time;
 * `gravity` / `angles` re-render at ~8 Hz for the on-screen level.
 */
export function useGravity() {
  const gravityRef = useRef(null);
  const [gravity, setGravity] = useState(null);
  const [angles, setAngles] = useState(null);
  const [available] = useState(() => !!NativeGravity?.isAvailable());

  useEffect(() => {
    if (!available) return;
    NativeGravity.start();
    let last = 0;
    const timer = setInterval(() => {
      const v = NativeGravity.read();
      if (v.length < 3) return;
      const [x, y, z] = v;
      const g = gravityRef.current;
      const k = 0.3; // light extra smoothing on top of the OS-fused sensor
      gravityRef.current = g ? { x: g.x + (x - g.x) * k, y: g.y + (y - g.y) * k, z: g.z + (z - g.z) * k } : { x, y, z };
      const now = Date.now();
      if (now - last > 120) {
        last = now;
        setGravity(gravityRef.current);
        setAngles(deviceAngles(gravityRef.current));
      }
    }, 50);
    return () => {
      clearInterval(timer);
      NativeGravity.stop();
    };
  }, [available]);

  return { gravityRef, gravity, angles, available };
}

async function requestLocationPermission() {
  if (Platform.OS !== 'android') return true;
  const r = await PermissionsAndroid.request(PermissionsAndroid.PERMISSIONS.ACCESS_FINE_LOCATION, {
    title: 'Location for inspections',
    message: 'PoleCheck tags each inspection with the pole location.',
    buttonPositive: 'Allow',
  });
  return r === PermissionsAndroid.RESULTS.GRANTED;
}

/** Continuous high-accuracy GPS fix while the inspect screen is open. */
export function useLocation() {
  const [position, setPosition] = useState(null);
  const [status, setStatus] = useState('pending');

  useEffect(() => {
    let watchId = null;
    let cancelled = false;
    Geolocation.setRNConfiguration({ skipPermissionRequests: true, locationProvider: 'auto' });
    requestLocationPermission()
      .then((granted) => {
        if (cancelled) return;
        if (!granted) return setStatus('denied');
        setStatus('searching');
        watchId = Geolocation.watchPosition(
          (p) => {
            setStatus('ok');
            setPosition({
              lat: p.coords.latitude,
              lng: p.coords.longitude,
              accuracy: p.coords.accuracy,
              altitude: p.coords.altitude,
              timestamp: new Date(p.timestamp).toISOString(),
            });
          },
          () => setStatus((s) => (s === 'ok' ? s : 'error')),
          { enableHighAccuracy: true, distanceFilter: 1, interval: 2000, fastestInterval: 1000 },
        );
      })
      .catch(() => setStatus('error'));
    return () => {
      cancelled = true;
      if (watchId != null) Geolocation.clearWatch(watchId);
    };
  }, []);

  return { position, status };
}
