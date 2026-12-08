import { useEffect, useRef, useState } from 'react';
import { Alert, Pressable, StyleSheet, Text, TextInput, View } from 'react-native';
import { useCameraPermission } from 'react-native-vision-camera';
import MeasureCameraView from '../../specs/MeasureCameraViewNativeComponent';
import NativeMeasureCamera from '../../specs/NativeMeasureCamera';
import { useLocation } from '../sensors';
import { Button, Chip } from '../components/ui';
import { C } from '../theme';

/**
 * Live AI measurement video. Everything drawn on the camera (pole box, axis, plumb line, tilt,
 * GPS, time) is rendered natively into the preview AND the recording, so the saved video is
 * exactly what the worker saw. Videos go to Gallery → Movies/PoleCheck.
 */
export default function VideoMeasureScreen({ active }) {
  const camPerm = useCameraPermission();
  const { position } = useLocation();
  const [poleId, setPoleId] = useState('');
  const [state, setState] = useState(null);
  const [busy, setBusy] = useState(false);
  const [clean, setClean] = useState(false);
  const lastSaved = useRef(null);

  // Keep the burned-in header text current.
  useEffect(() => {
    NativeMeasureCamera?.setInfo(poleId, position?.lat ?? NaN, position?.lng ?? NaN, position?.accuracy ?? NaN);
  }, [poleId, position]);

  // Clean mode = record with no overlay, for 3D photogrammetry on the PC.
  useEffect(() => {
    NativeMeasureCamera?.setClean(clean);
  }, [clean]);

  // Poll native state for the controls below the preview (~5 Hz).
  useEffect(() => {
    if (!active || !NativeMeasureCamera) return;
    const t = setInterval(() => setState(NativeMeasureCamera.getState()), 200);
    return () => clearInterval(t);
  }, [active]);

  if (!NativeMeasureCamera) {
    return <Center text="Live measurement isn't available on this platform yet (Android only)." />;
  }
  if (!camPerm.hasPermission) {
    return (
      <View style={styles.center}>
        <Text style={styles.msg}>Camera access is needed to record measurement videos.</Text>
        <Button title="Allow camera" style={styles.grow0} onPress={() => camPerm.requestPermission()} />
      </View>
    );
  }

  const recording = !!state?.recording;
  const toggle = async () => {
    if (busy) return;
    setBusy(true);
    try {
      if (recording) {
        const uri = await NativeMeasureCamera.stopRecording();
        lastSaved.current = uri;
        Alert.alert('Video saved', 'Find it in Gallery → Movies/PoleCheck.');
      } else {
        await NativeMeasureCamera.startRecording();
      }
    } catch (e) {
      Alert.alert('Recording problem', String(e?.message ?? e));
    } finally {
      setBusy(false);
    }
  };

  const status = !state ? 'Starting camera…'
    : state.error ? state.error
      : !state.modelLoaded ? (state.modelError ?? 'AI model not loaded')
        : state.detected ? `Pole ${Math.round((state.confidence ?? 0) * 100)}% · AI ${state.aiFps.toFixed(1)} fps`
          : `Looking for a pole… · AI ${state.aiFps.toFixed(1)} fps`;

  return (
    <View style={styles.screen}>
      <View style={styles.cam}>
        <MeasureCameraView style={StyleSheet.absoluteFill} active={active} />
      </View>
      <View style={styles.panel}>
        <View style={styles.modeRow}>
          <Text style={styles.modeLabel}>Record</Text>
          <Chip label="With measurements" selected={!clean} onPress={() => !recording && setClean(false)} />
          <Chip label="Clean (for 3D)" selected={clean} onPress={() => !recording && setClean(true)} />
        </View>
        <Text style={[styles.status, (state?.error || (state && !state.modelLoaded)) && styles.bad]} numberOfLines={2}>
          {status}
        </Text>
        <View style={styles.row}>
          <TextInput
            style={styles.input}
            value={poleId}
            onChangeText={setPoleId}
            placeholder="Pole ID (optional)"
            placeholderTextColor={C.muted}
            autoCapitalize="characters"
            editable={!recording}
          />
          <Pressable onPress={toggle} disabled={busy} style={[styles.rec, recording && styles.recOn]}>
            <View style={recording ? styles.stopIcon : styles.recIcon} />
          </Pressable>
        </View>
        <Text style={styles.hint}>
          {clean
            ? (recording ? `Recording clean video ${formatSecs(state?.seconds)}: walk slowly past the object, 2–5 m away` : 'Clean video for 3D: no overlay. Walk slowly past the object for 1–2 min, two passes, no zoom.')
            : (recording ? `Recording ${formatSecs(state?.seconds)}: hold steady, pole centred` : 'Tap ● to record. Overlays are saved into the video.')}
        </Text>
      </View>
    </View>
  );
}

const formatSecs = (s = 0) => `${String(Math.floor(s / 60)).padStart(2, '0')}:${String(Math.floor(s % 60)).padStart(2, '0')}`;

function Center({ text }) {
  return (
    <View style={styles.center}>
      <Text style={styles.msg}>{text}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: '#000' },
  cam: { flex: 1 },
  panel: { backgroundColor: C.card, padding: 12, borderTopWidth: 1, borderColor: C.border },
  status: { color: C.text, fontWeight: '600', marginBottom: 8 },
  modeRow: { flexDirection: 'row', alignItems: 'center', flexWrap: 'wrap', marginBottom: 4 },
  modeLabel: { color: C.text, fontWeight: '700', marginRight: 8, marginBottom: 8 },
  bad: { color: C.bad },
  row: { flexDirection: 'row', alignItems: 'center', gap: 12 },
  input: { flex: 1, backgroundColor: C.bg, borderWidth: 1, borderColor: C.border, borderRadius: 10, padding: 10, fontSize: 16, color: C.text },
  rec: { width: 64, height: 64, borderRadius: 32, borderWidth: 4, borderColor: C.border, alignItems: 'center', justifyContent: 'center', backgroundColor: '#fff' },
  recOn: { borderColor: C.bad },
  recIcon: { width: 40, height: 40, borderRadius: 20, backgroundColor: C.bad },
  stopIcon: { width: 24, height: 24, borderRadius: 4, backgroundColor: C.bad },
  hint: { color: C.muted, fontSize: 13, marginTop: 8 },
  center: { flex: 1, alignItems: 'center', justifyContent: 'center', padding: 24, backgroundColor: C.bg },
  msg: { color: C.text, textAlign: 'center', marginBottom: 12 },
  grow0: { flexGrow: 0, alignSelf: 'stretch' },
});
