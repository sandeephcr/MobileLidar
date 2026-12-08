import { useMemo, useState } from 'react';
import { Alert, Image, ScrollView, StyleSheet, Text, TextInput, View } from 'react-native';
import { useCameraPermission } from 'react-native-vision-camera';
import LiveCamera from '../components/LiveCamera';
import MarkPhoto from '../components/MarkPhoto';
import { Button, Chip, RiskBadge, formatTilt } from '../components/ui';
import { useGravity, useLocation } from '../sensors';
import { combineViews, deviceAngles, focalPx, poleTiltDeg } from '../lib/tilt';
import { CAMERA_LONG_FOV_DEG, DEFECTS, MAX_GOOD_PITCH_DEG, POLE_TYPES, VOLTAGES, assessRisk } from '../lib/config';
import { suggestDefects } from '../lib/ai';
import { addRecord } from '../store';
import { C } from '../theme';

const newPoleId = () => `P-${Date.now().toString(36).toUpperCase()}`;
const camFor = (shot) => ({ cx: shot.width / 2, cy: shot.height / 2, f: focalPx(shot.width, shot.height, CAMERA_LONG_FOV_DEG) });
const getSize = (uri) => new Promise((res, rej) => Image.getSize(uri, (w, h) => res({ w, h }), rej));

const emptyForm = () => ({ poleId: newPoleId(), poleType: POLE_TYPES[0], voltage: VOLTAGES[1], defects: [], notes: '' });

export default function InspectScreen({ onSaved, visible = true }) {
  const camPerm = useCameraPermission();
  const { gravityRef, gravity, angles, available: sensorAvailable } = useGravity();
  const { position, status: gpsStatus } = useLocation();

  const [stage, setStage] = useState('start'); // start | camera | mark | form
  const [views, setViews] = useState([]); // confirmed views
  const [shot, setShot] = useState(null); // photo being marked
  const [points, setPoints] = useState([]);
  const [form, setForm] = useState(emptyForm);
  const [saving, setSaving] = useState(false);

  const gpsText =
    gpsStatus === 'ok' && position ? `GPS ±${position.accuracy?.toFixed(0)} m`
      : gpsStatus === 'denied' ? 'GPS permission denied'
        : 'GPS: searching…';

  // ---------- tilt ----------
  const shotTilt = shot && points.length === 2 ? poleTiltDeg(points[0], points[1], shot.gravity, camFor(shot)) : null;
  const shotPitch = shot ? deviceAngles(shot.gravity)?.pitchDeg : null;

  const tilt = useMemo(() => {
    const t = views.map((v) => v.tiltDeg).filter((x) => x != null);
    if (t.length >= 2) return { deg: combineViews(t[0], t[1]), method: 'two-view' };
    if (t.length === 1) return { deg: Math.abs(t[0]), method: 'single-view' };
    return { deg: null, method: 'none' };
  }, [views]);

  const risk = assessRisk(tilt.deg, form.defects);

  // ---------- flow ----------
  const startInspection = async () => {
    if (!camPerm.hasPermission) {
      const granted = camPerm.canRequestPermission && (await camPerm.requestPermission());
      if (!granted) return Alert.alert('Camera needed', 'Allow camera access for PoleCheck in your phone Settings.');
    }
    setViews([]);
    setForm(emptyForm());
    setStage('camera');
  };

  const onCapture = async (pic) => {
    let { width, height } = pic;
    try {
      const s = await getSize(pic.uri); // decoded size; camera may report sensor (landscape) dims
      width = s.w;
      height = s.h;
    } catch {
      // keep camera-reported size
    }
    // The app is portrait-locked and the Image view applies EXIF rotation, so the displayed
    // photo is always portrait. Normalise dims to match what the worker taps on.
    if (width > height) [width, height] = [height, width];
    setShot({ ...pic, width, height, location: position });
    setPoints([]);
    setStage('mark');
  };

  const onTap = (p) => setPoints((prev) => (prev.length >= 2 ? [p] : [...prev, p]));

  const confirmView = (next) => {
    const v = {
      photoUri: shot.uri, width: shot.width, height: shot.height, gravity: shot.gravity, location: shot.location,
      base: points[0] ?? null, top: points[1] ?? null, tiltDeg: shotTilt, pitchDeg: shotPitch ?? null,
      sensor: !!shot.gravity, fovAssumedDeg: CAMERA_LONG_FOV_DEG,
    };
    const all = [...views, v];
    setViews(all);
    setShot(null);
    setPoints([]);
    if (next === 'camera') return setStage('camera');
    setStage('form');
    suggestDefects(all[0].photoUri).then((ids) =>
      ids.length && setForm((f) => ({ ...f, defects: [...new Set([...f.defects, ...ids])] })),
    );
  };

  const toggleDefect = (id) =>
    setForm((f) => ({ ...f, defects: f.defects.includes(id) ? f.defects.filter((d) => d !== id) : [...f.defects, id] }));

  const save = async () => {
    setSaving(true);
    try {
      const records = await addRecord({
        id: `${Date.now()}`,
        createdAt: new Date().toISOString(),
        location: views[0]?.location ?? position,
        ...form,
        tiltDeg: tilt.deg,
        tiltMethod: tilt.method,
        risk,
        views,
      });
      onSaved(records);
      setStage('start');
      setViews([]);
      Alert.alert('Saved', `${form.poleId} logged.`);
    } catch (e) {
      Alert.alert('Save failed', String(e?.message ?? e));
    } finally {
      setSaving(false);
    }
  };

  const discard = () =>
    Alert.alert('Discard inspection?', 'Photos and marks for this pole will be lost.', [
      { text: 'Keep', style: 'cancel' },
      { text: 'Discard', style: 'destructive', onPress: () => { setViews([]); setShot(null); setStage('start'); } },
    ]);

  // ---------- render ----------
  if (stage === 'camera') {
    const second = views.length === 1;
    return (
      <LiveCamera
        gravityRef={gravityRef}
        gravity={gravity}
        active={visible}
        angles={angles}
        sensorAvailable={sensorAvailable}
        gpsText={gpsText}
        title={second ? 'View 2 — side' : 'View 1 — front'}
        hint={second ? 'Walk ~90° around the pole, keep it centred' : 'Fit the whole pole in frame, keep it centred'}
        onCapture={onCapture}
        onCancel={() => (views.length ? setStage('form') : setStage('start'))}
      />
    );
  }

  if (stage === 'mark' && shot) {
    const msg = points.length === 0 ? 'Tap the BASE of the pole (where it meets the ground)'
      : points.length === 1 ? 'Now tap the TOP of the pole'
        : 'Tap again to re-mark';
    return (
      <ScrollView style={styles.screen} contentContainerStyle={styles.pad}>
        <Text style={styles.h2}>{msg}</Text>
        <MarkPhoto shot={shot} points={points} onTap={onTap} cam={camFor(shot)} />
        <View style={styles.card}>
          <Text style={styles.big}>{shotTilt == null ? 'Tilt: —' : `Apparent tilt: ${formatTilt(shotTilt)} ${shotTilt > 0 ? 'right' : shotTilt < 0 ? 'left' : ''}`}</Text>
          {!shot.gravity && <Text style={styles.warn}>No sensor reading — assumed phone was upright.</Text>}
          {shotPitch != null && Math.abs(shotPitch) > MAX_GOOD_PITCH_DEG && (
            <Text style={styles.warn}>Camera was tilted {shotPitch.toFixed(0)}° — step back and retake for better accuracy.</Text>
          )}
          <Text style={styles.muted}>Cyan dashed = true vertical. Orange = pole as marked.</Text>
        </View>
        <View style={styles.row}>
          <Button kind="secondary" title="Retake" onPress={() => setStage('camera')} />
          <Button kind="secondary" title="Skip tilt" onPress={() => confirmView('form')} />
        </View>
        {views.length === 0 && (
          <Button kind="secondary" title="Add side view (recommended)" disabled={points.length < 2} onPress={() => confirmView('camera')} style={styles.mt} />
        )}
        <Button title="Next: defects" disabled={points.length < 2} onPress={() => confirmView('form')} style={styles.mt} />
      </ScrollView>
    );
  }

  if (stage === 'form') {
    return (
      <ScrollView style={styles.screen} contentContainerStyle={styles.pad} keyboardShouldPersistTaps="handled">
        <View style={[styles.card, styles.rowBetween]}>
          <View>
            <Text style={styles.big}>Tilt {formatTilt(tilt.deg)}</Text>
            <Text style={styles.muted}>
              {tilt.method === 'two-view' ? 'From 2 views (true lean)' : tilt.method === 'single-view' ? '1 view — may underestimate' : 'Not measured'}
            </Text>
          </View>
          <RiskBadge risk={risk} />
        </View>

        <View style={styles.thumbs}>
          {views.map((v, i) => <Image key={i} source={{ uri: v.photoUri }} style={styles.thumb} />)}
        </View>

        <Text style={styles.label}>Pole ID</Text>
        <TextInput style={styles.input} value={form.poleId} onChangeText={(t) => setForm((f) => ({ ...f, poleId: t }))} autoCapitalize="characters" />

        <Text style={styles.label}>Pole type</Text>
        <View style={styles.wrap}>
          {POLE_TYPES.map((t) => <Chip key={t} label={t} selected={form.poleType === t} onPress={() => setForm((f) => ({ ...f, poleType: t }))} />)}
        </View>

        <Text style={styles.label}>Voltage</Text>
        <View style={styles.wrap}>
          {VOLTAGES.map((t) => <Chip key={t} label={t} selected={form.voltage === t} onPress={() => setForm((f) => ({ ...f, voltage: t }))} />)}
        </View>

        <Text style={styles.label}>Defects seen</Text>
        <View style={styles.wrap}>
          {DEFECTS.map((d) => (
            <Chip key={d.id} label={d.label} selected={form.defects.includes(d.id)} onPress={() => toggleDefect(d.id)} color={d.severity === 'critical' ? C.bad : '#c2410c'} />
          ))}
        </View>

        <Text style={styles.label}>Notes</Text>
        <TextInput style={[styles.input, { minHeight: 70 }]} multiline value={form.notes} onChangeText={(t) => setForm((f) => ({ ...f, notes: t }))} placeholder="Landmark, feeder name, access issues…" />

        <Text style={styles.muted}>
          {(views[0]?.location ?? position) ? `Location ±${(views[0]?.location ?? position).accuracy?.toFixed(0)} m` : 'No GPS fix — record will save without location'}
        </Text>

        <View style={[styles.row, styles.mt]}>
          <Button kind="secondary" title="Discard" onPress={discard} />
          <Button title={saving ? 'Saving…' : 'Save inspection'} onPress={save} disabled={saving} />
        </View>
      </ScrollView>
    );
  }

  return (
    <View style={[styles.screen, styles.center]}>
      <Text style={styles.h1}>Inspect a pole</Text>
      <Text style={[styles.muted, styles.centerText]}>
        Photograph the pole from the front and the side. The app measures tilt using the phone’s motion sensor, then you record defects.
      </Text>
      <Text style={[styles.muted, styles.mt]}>{gpsText}</Text>
      <Button title="Start inspection" onPress={startInspection} style={[styles.mt, { flexGrow: 0, alignSelf: 'stretch' }]} />
    </View>
  );
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: C.bg },
  pad: { padding: 16, paddingBottom: 40 },
  center: { alignItems: 'center', justifyContent: 'center', padding: 24 },
  centerText: { textAlign: 'center' },
  h1: { fontSize: 24, fontWeight: '800', color: C.text, marginBottom: 8 },
  h2: { fontSize: 16, fontWeight: '700', color: C.text, marginBottom: 10 },
  big: { fontSize: 20, fontWeight: '800', color: C.text },
  muted: { color: C.muted, fontSize: 14, marginTop: 4 },
  warn: { color: C.bad, fontSize: 14, marginTop: 6, fontWeight: '600' },
  card: { backgroundColor: C.card, borderRadius: 12, padding: 14, marginVertical: 12, borderWidth: 1, borderColor: C.border },
  row: { flexDirection: 'row', gap: 10 },
  rowBetween: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center' },
  wrap: { flexDirection: 'row', flexWrap: 'wrap' },
  label: { fontSize: 14, fontWeight: '700', color: C.text, marginTop: 14, marginBottom: 6 },
  input: { backgroundColor: C.card, borderWidth: 1, borderColor: C.border, borderRadius: 10, padding: 12, fontSize: 16, color: C.text },
  thumbs: { flexDirection: 'row', gap: 8 },
  thumb: { width: 90, height: 120, borderRadius: 8, backgroundColor: '#000' },
  mt: { marginTop: 12 },
});
