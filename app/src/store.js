// Offline-first storage: records as JSON in AsyncStorage, photos as files in the app's documents folder.
import AsyncStorage from '@react-native-async-storage/async-storage';
import * as RNFS from '@dr.pogodin/react-native-fs';
import Share from 'react-native-share';

const KEY = 'polecheck.inspections.v1';
const PHOTO_DIR = `${RNFS.DocumentDirectoryPath}/photos`;

export const toUri = (path) => (path.startsWith('file://') ? path : `file://${path}`);
const toPath = (uri) => uri.replace(/^file:\/\//, '');

export async function loadRecords() {
  const raw = await AsyncStorage.getItem(KEY);
  return raw ? JSON.parse(raw) : [];
}

async function saveAll(records) {
  await AsyncStorage.setItem(KEY, JSON.stringify(records));
  return records;
}

/** Copies temporary camera photos into permanent storage, then prepends the record. */
export async function addRecord(record) {
  await RNFS.mkdir(PHOTO_DIR);
  const views = [];
  for (const [i, view] of record.views.entries()) {
    const dest = `${PHOTO_DIR}/${record.id}-${i + 1}.jpg`;
    await RNFS.copyFile(toPath(view.photoUri), dest);
    views.push({ ...view, photoUri: toUri(dest) });
  }
  const records = await loadRecords();
  return saveAll([{ ...record, views }, ...records]);
}

export async function deleteRecord(id) {
  const records = await loadRecords();
  const rec = records.find((r) => r.id === id);
  for (const v of rec?.views ?? []) {
    const p = toPath(v.photoUri);
    if (await RNFS.exists(p)) await RNFS.unlink(p);
  }
  return saveAll(records.filter((r) => r.id !== id));
}

// ---------- export ----------

const csvCell = (v) => {
  const s = v == null ? '' : String(v);
  return /[",\n]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
};

export function toCSV(records) {
  const head = ['pole_id', 'created_at', 'lat', 'lng', 'gps_accuracy_m', 'pole_type', 'voltage', 'tilt_deg', 'tilt_method', 'risk', 'defects', 'notes'];
  const rows = records.map((r) => [
    r.poleId, r.createdAt, r.location?.lat, r.location?.lng, r.location?.accuracy?.toFixed(1),
    r.poleType, r.voltage, r.tiltDeg?.toFixed(2), r.tiltMethod, r.risk, r.defects.join('|'), r.notes,
  ]);
  return [head, ...rows].map((row) => row.map(csvCell).join(',')).join('\n');
}

export function toGeoJSON(records) {
  return JSON.stringify({
    type: 'FeatureCollection',
    features: records.filter((r) => r.location).map((r) => ({
      type: 'Feature',
      geometry: { type: 'Point', coordinates: [r.location.lng, r.location.lat] },
      properties: {
        pole_id: r.poleId, created_at: r.createdAt, gps_accuracy_m: r.location.accuracy,
        pole_type: r.poleType, voltage: r.voltage, tilt_deg: r.tiltDeg, tilt_method: r.tiltMethod,
        risk: r.risk, defects: r.defects, notes: r.notes,
      },
    })),
  }, null, 2);
}

export async function shareExport(records, format) {
  const stamp = new Date().toISOString().slice(0, 10);
  const isCsv = format === 'csv';
  const filename = `polecheck-${stamp}.${isCsv ? 'csv' : 'geojson'}`;
  const path = `${RNFS.CachesDirectoryPath}/${filename}`;
  await RNFS.writeFile(path, isCsv ? toCSV(records) : toGeoJSON(records), 'utf8');
  await Share.open({ url: toUri(path), type: isCsv ? 'text/csv' : 'application/geo+json', filename, failOnCancel: false });
}
