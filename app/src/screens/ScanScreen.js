import { useCallback, useEffect, useState } from 'react';
import { Alert, FlatList, Pressable, ScrollView, StyleSheet, Text, TextInput, View } from 'react-native';
import { useCameraPermission } from 'react-native-vision-camera';
import * as RNFS from '@dr.pogodin/react-native-fs';
import Share from 'react-native-share';
import NativeScan from '../../specs/NativeScan';
import ScanView from '../../specs/ScanViewNativeComponent';
import PointCloudView from '../../specs/PointCloudViewNativeComponent';
import { useLocation } from '../sensors';
import { Button, Chip } from '../components/ui';
import { fmtLen, useUnits } from '../units';
import { C } from '../theme';

const SCAN_DIR = `${RNFS.DocumentDirectoryPath}/scans`;

const TRACKING_HINTS = {
  tracking: null,
  starting: 'Starting AR…',
  stopped: 'AR stopped',
  'paused:NONE': 'Initialising: move the phone slowly side to side',
  'paused:INSUFFICIENT_FEATURES': 'Not enough detail: aim at textured surfaces',
  'paused:EXCESSIVE_MOTION': 'Moving too fast: slow down',
  'paused:INSUFFICIENT_LIGHT': 'Too dark for tracking',
  'paused:CAMERA_UNAVAILABLE': 'Camera in use by another app',
  'paused:BAD_STATE': 'AR error: go back and start again',
};

/** 3D tab: live ARCore point-cloud scan of any object (poles, equipment, rooms…) → .pcd/.ply → in-app 3D viewer. */
export default function ScanScreen({ active }) {
  const [units, setUnits] = useUnits();
  const [mode, setMode] = useState('list'); // list | scan | view
  const [scans, setScans] = useState([]);
  const [viewing, setViewing] = useState(null);

  const refresh = useCallback(async () => {
    try {
      if (!(await RNFS.exists(SCAN_DIR))) return setScans([]);
      const files = (await RNFS.readDir(SCAN_DIR)).filter((f) => f.name.endsWith('.json') && !f.name.endsWith('.measurements.json') && !f.name.endsWith('.objects.json'));
      const metas = await Promise.all(files.map(async (f) => {
        const meta = JSON.parse(await RNFS.readFile(f.path, 'utf8'));
        return { ...meta, base: f.path.replace(/\.json$/, ''), name: f.name.replace(/\.json$/, '') };
      }));
      setScans(metas.sort((a, b) => (b.createdAt ?? '').localeCompare(a.createdAt ?? '')));
    } catch (e) {
      Alert.alert('Could not read scans', String(e?.message ?? e));
    }
  }, []);

  useEffect(() => { if (active) refresh(); }, [active, refresh]);

  if (!NativeScan) return <Msg text="3D scanning is Android-only for now." />;
  if (mode === 'scan') {
    return (
      <LiveScan
        active={active}
        onDone={async (meta) => {
          await refresh();
          if (meta) { setViewing({ ...meta, name: meta.base.split('/').pop() }); setMode('view'); } else setMode('list');
        }}
      />
    );
  }
  if (mode === 'view' && viewing) return <Viewer scan={viewing} onBack={() => setMode('list')} onDeleted={async () => { await refresh(); setMode('list'); }} />;

  return (
    <View style={styles.screen}>
      <View style={[styles.bar, styles.rowCenter]}>
        <Button title="New 3D scan" onPress={() => setMode('scan')} />
        <UnitsToggle units={units} onChange={setUnits} />
      </View>
      <FlatList
        data={scans}
        keyExtractor={(s) => s.base}
        contentContainerStyle={styles.listPad}
        ListEmptyComponent={
          <Text style={styles.empty}>
            No scans yet. Scan any object — a pole, transformer, vehicle, room — by walking around it. You get a coloured point cloud saved as .pcd and .ply.
          </Text>
        }
        renderItem={({ item }) => (
          <Pressable style={styles.card} onPress={() => { setViewing(item); setMode('view'); }}>
            <Text style={styles.title}>{item.poleId || item.name}</Text>
            <Text style={styles.line}>
              {fmtPoints(item.points)} points · {fmtSize(item, units)}
            </Text>
            <Text style={styles.meta}>
              {item.createdAt ? new Date(item.createdAt).toLocaleString() : ''} · {item.gps ? `±${Math.round(item.gps.accuracyM)} m GPS` : 'no GPS'} · {item.depthMode === 'arcore_feature_points' ? 'sparse (no depth)'
                : item.depthMode === 'arcore_full_depth' ? 'close-up depth'
                  : item.depthMode?.startsWith('ai_') ? 'street (AI depth)' : 'raw depth'}
            </Text>
          </Pressable>
        )}
      />
    </View>
  );
}

function LiveScan({ active, onDone }) {
  const camPerm = useCameraPermission();
  const { position } = useLocation();
  const [avail] = useState(() => NativeScan.availability());
  const [state, setState] = useState(null);
  const [poleId, setPoleId] = useState('');
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    NativeScan.setInfo(poleId, position?.lat ?? NaN, position?.lng ?? NaN, position?.accuracy ?? NaN);
  }, [poleId, position]);

  useEffect(() => {
    NativeScan.reset();
    const t = setInterval(() => setState(NativeScan.getState()), 250);
    return () => { clearInterval(t); NativeScan.setCapturing(false); };
  }, []);

  if (!camPerm.hasPermission) {
    return (
      <View style={styles.center}>
        <Text style={styles.msg}>Camera access is needed for 3D scanning.</Text>
        <Button title="Allow camera" style={styles.grow0} onPress={() => camPerm.requestPermission()} />
      </View>
    );
  }
  if (avail !== 'supported') {
    return (
      <View style={styles.center}>
        <Text style={styles.msg}>
          {avail === 'needs_install' ? 'Install or update “Google Play Services for AR” from the Play Store, then try again.' : `This phone can't run ARCore (${avail}).`}
        </Text>
        <Button title="Back" kind="secondary" style={styles.grow0} onPress={() => onDone(null)} />
      </View>
    );
  }

  const capturing = !!state?.capturing;
  const street = state?.mode === 'street';
  const switchMode = (m) => {
    if ((state?.points ?? 0) > 0 && m !== state?.mode) {
      Alert.alert('Switch mode?', 'The current unsaved points will be cleared.', [
        { text: 'Cancel', style: 'cancel' },
        { text: 'Switch', onPress: () => NativeScan.setMode(m) },
      ]);
    } else {
      NativeScan.setMode(m);
    }
  };
  const hint = state?.message ?? TRACKING_HINTS[state?.tracking] ?? (state?.tracking?.startsWith('paused') ? 'Tracking lost: move slowly' : null);

  const MIN_STREET_FRAMES = 10;
  const save = async () => {
    if (street && (state?.keyframes ?? 0) < MIN_STREET_FRAMES) {
      const go = await new Promise((resolve) =>
        Alert.alert(
          'Scan is very short',
          `Only ${state?.keyframes ?? 0} AI frames were used (aim for ${MIN_STREET_FRAMES}+). Short street scans come out rough and noisy. Keep scanning, or save anyway?`,
          [
            { text: 'Keep scanning', style: 'cancel', onPress: () => resolve(false) },
            { text: 'Save anyway', onPress: () => resolve(true) },
          ],
        ),
      );
      if (!go) return;
    }
    doSave();
  };

  const doSave = async () => {
    NativeScan.setCapturing(false);
    setSaving(true);
    try {
      const meta = JSON.parse(await NativeScan.save());
      onDone(meta);
    } catch (e) {
      Alert.alert('Save failed', String(e?.message ?? e));
    } finally {
      setSaving(false);
    }
  };

  return (
    <View style={styles.screen}>
      <View style={styles.flex}>
        <ScanView style={StyleSheet.absoluteFill} active={active} />
        <View style={styles.hud} pointerEvents="none">
          <Text style={styles.hudBig}>{fmtPoints(state?.points ?? 0)} points</Text>
          {state ? (
            <Text style={state.depthSupported ? styles.hudOk : styles.hudWarn}>
              {state.depthSupported ? 'Depth: ON (dense)' : 'Depth: NOT SUPPORTED on this phone (sparse points only)'}
            </Text>
          ) : null}
          {street && state ? (
            <Text style={styles.hudText}>
              AI depth: {state.keyframes} frames used · {state.skipped} skipped{state.aiMs ? ` · ${state.aiMs} ms each` : ''}
              {Number.isFinite(state.fitError) ? ` · scale fit ±${(state.fitError * 100).toFixed(0)}%` : ''}
            </Text>
          ) : null}
          {street && capturing && (state?.keyframes ?? 0) < MIN_STREET_FRAMES ? (
            <Text style={styles.hudWarn}>
              Keep moving slowly: {state?.keyframes ?? 0}/{MIN_STREET_FRAMES} frames (new frames need ~10 cm of movement)
            </Text>
          ) : null}
          {hint ? <Text style={styles.hudWarn}>{hint}</Text> : null}
          {state?.full ? <Text style={styles.hudWarn}>Point limit reached: save now</Text> : null}
        </View>
      </View>
      <View style={styles.panel}>
        <View style={styles.rowCenter}>
          <Text style={styles.label}>Mode</Text>
          <View style={styles.units}>
            <Chip label="Close-up" selected={!street} onPress={() => switchMode('closeup')} />
            <Chip label="Street (AI)" selected={street} onPress={() => switchMode('street')} />
          </View>
        </View>
        <Text style={styles.help}>
          {street
            ? (capturing
              ? 'Walk slowly along the street, phone level, 5–15 m from poles. Keep some ground within ~4 m in view so the AI can set scale.'
              : 'Street (AI): depth AI maps the scene out to ~25 m. Less precise far away (±5–10%), no wires.')
            : (capturing
              ? 'Walk slowly around the object, 1–3 m away. Sweep top to bottom. Watch the coloured points fill in.'
              : 'Close-up: precise ARCore depth within ~5 m. Tap Capture, then walk around the object.')}
        </Text>
        <TextInput style={styles.input} value={poleId} onChangeText={setPoleId} placeholder="Name, e.g. pole P-102 or DT-7 (optional)" placeholderTextColor={C.muted} autoCapitalize="characters" />
        <View style={styles.row}>
          <Button kind="secondary" title="Cancel" onPress={() => onDone(null)} />
          <Button kind="secondary" title="Reset" onPress={() => NativeScan.reset()} />
          <Button title={capturing ? 'Pause' : 'Capture'} onPress={() => NativeScan.setCapturing(!capturing)} />
        </View>
        <Button title={saving ? 'Saving…' : 'Save .pcd + .ply'} onPress={save} disabled={saving || !state?.points} style={styles.mt} />
      </View>
    </View>
  );
}

function Viewer({ scan, onBack, onDeleted }) {
  const [units, setUnits] = useUnits();
  const [measuring, setMeasuring] = useState(false);
  const [meas, setMeas] = useState({ pending: false, items: [] });
  const [colorMode, setColorMode] = useState('gold');
  const [seg, setSeg] = useState({ status: 'idle', segments: [] });

  // Measurements live in the native view; poll them for the list below the viewer.
  useEffect(() => {
    const read = () => {
      try {
        setMeas(JSON.parse(NativeScan.getMeasurements()));
        setSeg(JSON.parse(NativeScan.getSegments()));
      } catch { /* viewer not ready yet */ }
    };
    read();
    const t = setInterval(read, 300);
    return () => clearInterval(t);
  }, []);

  const share = async () => {
    try {
      const urls = [];
      for (const ext of ['pcd', 'ply', 'measurements.json', 'objects.pcd', 'objects.ply', 'objects.json']) {
        const src = `${scan.base}.${ext}`;
        if (!(await RNFS.exists(src))) continue;
        // The share sheet can only read from the cache folder, so copy there first.
        const dest = `${RNFS.CachesDirectoryPath}/${scan.name}.${ext}`;
        if (await RNFS.exists(dest)) await RNFS.unlink(dest);
        await RNFS.copyFile(src, dest);
        urls.push(`file://${dest}`);
      }
      await Share.open({ urls, type: 'application/octet-stream', failOnCancel: false });
    } catch (e) {
      Alert.alert('Share failed', String(e?.message ?? e));
    }
  };

  const remove = () =>
    Alert.alert('Delete scan?', 'Removes the .pcd, .ply and metadata from this phone.', [
      { text: 'Cancel', style: 'cancel' },
      {
        text: 'Delete', style: 'destructive', onPress: async () => {
          for (const ext of ['pcd', 'ply', 'json', 'measurements.json', 'objects.pcd', 'objects.ply', 'objects.json']) {
            const p = `${scan.base}.${ext}`;
            if (await RNFS.exists(p)) await RNFS.unlink(p);
          }
          onDeleted();
        },
      },
    ]);

  return (
    <View style={styles.screen}>
      <View style={styles.flex}>
        <PointCloudView style={StyleSheet.absoluteFill} source={`${scan.base}.ply`} measureMode={measuring} units={units} colorMode={colorMode} />
        <View style={styles.hud} pointerEvents="none">
          <Text style={styles.hudBig}>{scan.poleId || scan.name}</Text>
          <Text style={styles.hudText}>{fmtPoints(scan.points)} pts · {fmtSize(scan, units)} · grid = 1 m</Text>
          {scan.keyframes != null ? (
            <Text style={styles.hudText}>
              AI frames {scan.keyframes} used · {scan.skippedFrames ?? 0} skipped · kept {fmtPoints(scan.points)} of {fmtPoints(scan.rawPoints)} raw
            </Text>
          ) : null}
          <Text style={measuring ? styles.hudWarn : styles.hudText}>
            {measuring
              ? (meas.pending ? 'Tap the SECOND point' : 'Measure: tap the FIRST point (drag still rotates)')
              : 'Drag to rotate · pinch to zoom'}
          </Text>
        </View>
      </View>
      <View style={styles.panel}>
        <View style={styles.row}>
          <Button kind={measuring ? 'primary' : 'secondary'} title={measuring ? 'Measuring ✓' : 'Measure'} onPress={() => setMeasuring((m) => !m)} />
          <Button kind="secondary" title="Undo" onPress={() => NativeScan.measureUndo()} disabled={!meas.pending && !meas.items.length} />
          <Button kind="secondary" title="Clear" onPress={() => NativeScan.measureClear()} disabled={!meas.items.length} />
          <UnitsToggle units={units} onChange={setUnits} />
        </View>
        <View style={styles.rowCenter}>
          <Text style={styles.label}>Colour</Text>
          <View style={styles.units}>
            <Chip label="Gold" selected={colorMode === 'gold'} onPress={() => setColorMode('gold')} />
            <Chip label="Objects" selected={colorMode === 'objects'} onPress={() => setColorMode('objects')} />
          </View>
          {colorMode === 'objects' && seg.status === 'running' ? <Text style={styles.help}>Finding objects…</Text> : null}
          {colorMode === 'objects' && seg.status === 'error' ? <Text style={styles.errText}>Segmentation failed</Text> : null}
        </View>
        {colorMode === 'objects' && seg.status === 'done' && (
          <ScrollView style={styles.measList}>
            {(() => {
              const found = seg.segments.filter((g) => g.kind === 'object' || g.kind === 'pole / post').length;
              return (
                <Text style={found <= 1 ? styles.errText : styles.help}>
                  {found} object{found === 1 ? '' : 's'} found{found <= 1 ? ': objects may be touching, or too close to walls/floor. Scan with gaps around each object.' : ''}
                </Text>
              );
            })()}
            {seg.segments.filter((g) => g.kind !== 'noise').map((g) => (
              <View key={g.id} style={styles.legendRow}>
                <View style={[styles.swatch, { backgroundColor: g.color }]} />
                <Text style={styles.measRow}>
                  <Text style={styles.measId}>{g.kind === 'object' ? `Object ${g.id}` : cap(g.kind)}</Text>
                  {`  ${g.sizeM.map((v) => fmtLen(v, units, false)).join(' × ')} ${units} · ${fmtPoints(g.points)} pts`}
                </Text>
              </View>
            ))}
          </ScrollView>
        )}
        {meas.items.length > 0 && (
          <ScrollView style={styles.measList}>
            {meas.items.map((m, i) => (
              <Text key={i} style={styles.measRow}>
                <Text style={styles.measId}>M{i + 1}  {fmtLen(m.distanceM, units)}</Text>
                {`   ↕ vertical ${fmtLen(m.verticalM, units)}   ↔ horizontal ${fmtLen(m.horizontalM, units)}`}
              </Text>
            ))}
          </ScrollView>
        )}
        <View style={styles.row}>
          <Button kind="secondary" title="Back" onPress={onBack} />
          <Button kind="secondary" title="Delete" onPress={remove} />
          <Button title="Share files" onPress={share} />
        </View>
      </View>
    </View>
  );
}

/** Bounding-box size W × D × H in metres (axis-aligned, Z up). */
const fmtSize = (m, units = 'm') => {
  if (!m?.min || !m?.max) return 'size —';
  const [w, d, h] = [0, 1, 2].map((k) => fmtLen(m.max[k] - m.min[k], units, false));
  return `${w} × ${d} × ${h} ${units} (W×D×H)`;
};

/** m / cm switch — a display setting only; files always stay in metres. */
function UnitsToggle({ units, onChange }) {
  return (
    <View style={styles.units}>
      <Chip label="m" selected={units === 'm'} onPress={() => onChange('m')} />
      <Chip label="cm" selected={units === 'cm'} onPress={() => onChange('cm')} />
    </View>
  );
}

const cap = (t) => t.charAt(0).toUpperCase() + t.slice(1);

const fmtPoints = (n = 0) => (n >= 1e6 ? `${(n / 1e6).toFixed(2)}M` : n >= 1e3 ? `${(n / 1e3).toFixed(1)}k` : String(n));

function Msg({ text }) {
  return (
    <View style={styles.center}>
      <Text style={styles.msg}>{text}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: C.bg },
  flex: { flex: 1, backgroundColor: '#000' },
  bar: { padding: 12 },
  listPad: { padding: 12, paddingTop: 0 },
  empty: { color: C.muted, textAlign: 'center', marginTop: 40, paddingHorizontal: 24 },
  card: { backgroundColor: C.card, borderRadius: 12, borderWidth: 1, borderColor: C.border, padding: 12, marginBottom: 10 },
  title: { fontSize: 16, fontWeight: '800', color: C.text },
  line: { color: C.text, marginTop: 4 },
  meta: { color: C.muted, fontSize: 12, marginTop: 4 },
  hud: { position: 'absolute', left: 10, top: 10, right: 10, backgroundColor: 'rgba(0,0,0,0.55)', borderRadius: 10, padding: 10 },
  hudBig: { color: '#fff', fontSize: 18, fontWeight: '800' },
  hudText: { color: '#e2e8f0', fontSize: 13, marginTop: 2 },
  hudOk: { color: '#4ade80', fontSize: 13, marginTop: 2, fontWeight: '600' },
  hudWarn: { color: '#fde047', fontSize: 14, marginTop: 4, fontWeight: '600' },
  panel: { backgroundColor: C.card, padding: 12, borderTopWidth: 1, borderColor: C.border, gap: 10 },
  help: { color: C.muted, fontSize: 13 },
  input: { backgroundColor: C.bg, borderWidth: 1, borderColor: C.border, borderRadius: 10, padding: 10, fontSize: 16, color: C.text },
  row: { flexDirection: 'row', gap: 10 },
  mt: { marginTop: 0 },
  center: { flex: 1, alignItems: 'center', justifyContent: 'center', padding: 24, backgroundColor: C.bg },
  msg: { color: C.text, textAlign: 'center', marginBottom: 12 },
  grow0: { flexGrow: 0, alignSelf: 'stretch' },
  measList: { maxHeight: 110 },
  legendRow: { flexDirection: 'row', alignItems: 'center', gap: 8 },
  swatch: { width: 14, height: 14, borderRadius: 3 },
  label: { color: C.text, fontWeight: '700' },
  errText: { color: C.bad },
  rowCenter: { flexDirection: 'row', alignItems: 'center', gap: 10 },
  units: { flexDirection: 'row', alignItems: 'center', marginBottom: -8 },
  measRow: { color: C.text, fontSize: 13, paddingVertical: 3 },
  measId: { fontWeight: '800', color: C.primary },
});
