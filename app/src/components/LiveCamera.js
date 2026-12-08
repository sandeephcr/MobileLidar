import { useState } from 'react';
import { ActivityIndicator, Alert, Pressable, StyleSheet, Text, View } from 'react-native';
import { Camera, CommonResolutions, usePhotoOutput } from 'react-native-vision-camera';
import { toUri } from '../store';
import Svg, { Line } from 'react-native-svg';
import { upInDevice } from '../lib/tilt';
import { MAX_GOOD_PITCH_DEG } from '../lib/config';
import { C } from '../theme';

/**
 * Viewfinder with a live plumb line (true vertical from the phone's gravity sensor) drawn through
 * the centre. The worker lines the pole up with the centre of the frame and can see the lean live.
 */
export default function LiveCamera({ active = true, gravityRef, gravity, angles, sensorAvailable, title, hint, gpsText, onCapture, onCancel }) {
  const photoOutput = usePhotoOutput({ targetResolution: CommonResolutions.FHD_4_3, containerFormat: 'jpeg', quality: 0.8 });
  const [ready, setReady] = useState(false);
  const [busy, setBusy] = useState(false);
  const [box, setBox] = useState({ w: 0, h: 0 });

  const snap = async () => {
    if (!ready || busy) return;
    setBusy(true);
    const shotGravity = gravityRef.current ? { ...gravityRef.current } : null; // sensor state at shutter
    try {
      const pic = await photoOutput.capturePhotoToFile({ enableShutterSound: true }, {});
      await onCapture({ uri: toUri(pic.filePath), width: pic.width, height: pic.height, gravity: shotGravity });
    } catch (e) {
      Alert.alert('Capture failed', String(e?.message ?? e));
    } finally {
      setBusy(false);
    }
  };

  // At the image centre the plumb direction is just gravity projected onto the screen plane.
  const d = upInDevice(gravity);
  const ux = d ? d.x : 0;
  const uy = d ? -d.y : -1;
  const n = Math.hypot(ux, uy) || 1;
  const L = Math.max(box.w, box.h);
  const cx = box.w / 2;
  const cy = box.h / 2;

  const roll = angles?.rollDeg ?? 0;
  const pitch = angles?.pitchDeg ?? 0;
  const level = Math.abs(roll) < 2;
  const steep = Math.abs(pitch) > MAX_GOOD_PITCH_DEG;

  return (
    <View style={styles.wrap}>
      <View style={styles.header}>
        <Text style={styles.title}>{title}</Text>
        <Text style={styles.hint}>{hint}</Text>
      </View>
      <View style={styles.viewfinder} onLayout={(e) => setBox({ w: e.nativeEvent.layout.width, h: e.nativeEvent.layout.height })}>
        <Camera
          style={StyleSheet.absoluteFill}
          device="back"
          isActive={active}
          outputs={[photoOutput]}
          orientationSource="interface"
          resizeMode="cover"
          enableNativeTapToFocusGesture
          onStarted={() => setReady(true)}
          onError={(e) => Alert.alert('Camera error', String(e?.message ?? e))}
        />
        <Svg style={StyleSheet.absoluteFill} pointerEvents="none">
          {box.w > 0 && (
            <Line
              x1={cx - (ux / n) * L} y1={cy - (uy / n) * L}
              x2={cx + (ux / n) * L} y2={cy + (uy / n) * L}
              stroke={C.plumb} strokeWidth={2} strokeDasharray="10,6"
            />
          )}
        </Svg>
        <View style={styles.hud} pointerEvents="none">
          {sensorAvailable ? (
            <>
              <Text style={[styles.hudText, { color: level ? '#4ade80' : '#fde047' }]}>
                Phone roll {roll.toFixed(1)}° {level ? '✓' : ''}
              </Text>
              <Text style={[styles.hudText, steep && { color: '#fca5a5' }]}>
                Camera pitch {pitch.toFixed(0)}°{steep ? ' — step back' : ''}
              </Text>
            </>
          ) : (
            <Text style={[styles.hudText, { color: '#fca5a5' }]}>No motion sensor — tilt will assume phone is upright</Text>
          )}
          <Text style={styles.hudText}>{gpsText}</Text>
        </View>
      </View>
      <View style={styles.controls}>
        <Pressable onPress={onCancel} style={styles.side} hitSlop={12}>
          <Text style={styles.sideText}>Cancel</Text>
        </Pressable>
        <Pressable onPress={snap} disabled={!ready || busy} style={({ pressed }) => [styles.shutter, pressed && { opacity: 0.6 }]}>
          {busy || !ready ? <ActivityIndicator color={C.text} /> : null}
        </Pressable>
        <View style={styles.side} />
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  wrap: { flex: 1, backgroundColor: '#000' },
  header: { padding: 12, backgroundColor: '#000' },
  title: { color: '#fff', fontSize: 17, fontWeight: '700' },
  hint: { color: '#cbd5e1', fontSize: 13, marginTop: 2 },
  viewfinder: { flex: 1, overflow: 'hidden' },
  hud: { position: 'absolute', left: 8, top: 8, backgroundColor: 'rgba(0,0,0,0.55)', padding: 8, borderRadius: 8 },
  hudText: { color: '#fff', fontSize: 13, fontVariant: ['tabular-nums'] },
  controls: { flexDirection: 'row', alignItems: 'center', justifyContent: 'space-between', padding: 18, backgroundColor: '#000' },
  side: { width: 80 },
  sideText: { color: '#fff', fontSize: 16 },
  shutter: { width: 72, height: 72, borderRadius: 36, backgroundColor: '#fff', borderWidth: 5, borderColor: '#94a3b8', alignItems: 'center', justifyContent: 'center' },
});
