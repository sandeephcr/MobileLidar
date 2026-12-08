import { StyleSheet, Text, View } from 'react-native';
import MapView, { Marker } from 'react-native-maps';
import { RISK, DEFECTS, MAPS_ENABLED } from '../lib/config';
import { formatTilt } from '../components/ui';
import { C } from '../theme';

const INDIA = { latitude: 22.5, longitude: 79, latitudeDelta: 20, longitudeDelta: 20 };

export default function MapScreen({ records }) {
  const located = records.filter((r) => r.location);
  const first = located[0]?.location;
  const region = first ? { latitude: first.lat, longitude: first.lng, latitudeDelta: 0.01, longitudeDelta: 0.01 } : INDIA;

  if (!MAPS_ENABLED) {
    return (
      <View style={styles.off}>
        <Text style={styles.offTitle}>Map not configured</Text>
        <Text style={styles.offText}>Add a Google Maps API key (see README) to see poles on a map.</Text>
        {located.slice(0, 20).map((r) => (
          <Text key={r.id} style={styles.offText}>
            {r.poleId}: {r.location.lat.toFixed(6)}, {r.location.lng.toFixed(6)} · {(RISK[r.risk] ?? RISK.unknown).label}
          </Text>
        ))}
      </View>
    );
  }

  return (
    <View style={styles.fill}>
      <MapView style={styles.fill} initialRegion={region} showsUserLocation>
        {located.map((r) => (
          <Marker
            key={r.id}
            coordinate={{ latitude: r.location.lat, longitude: r.location.lng }}
            pinColor={(RISK[r.risk] ?? RISK.unknown).color}
            title={`${r.poleId} · ${(RISK[r.risk] ?? RISK.unknown).label}`}
            description={`Tilt ${formatTilt(r.tiltDeg)}${r.defects.length ? ' · ' + r.defects.map((id) => DEFECTS.find((d) => d.id === id)?.label ?? id).join(', ') : ''}`}
          />
        ))}
      </MapView>
      <View style={styles.legend} pointerEvents="none">
        {['critical', 'warn', 'ok'].map((k) => (
          <View key={k} style={styles.legendItem}>
            <View style={[styles.dot, { backgroundColor: RISK[k].color }]} />
            <Text style={styles.legendText}>{RISK[k].label} ({located.filter((r) => r.risk === k).length})</Text>
          </View>
        ))}
        {located.length === 0 && <Text style={styles.legendText}>No geotagged inspections yet</Text>}
      </View>
    </View>
  );
}

const styles = StyleSheet.create({
  fill: { flex: 1 },
  off: { flex: 1, padding: 20, backgroundColor: C.bg },
  offTitle: { fontSize: 18, fontWeight: '800', color: C.text, marginBottom: 6 },
  offText: { color: C.muted, marginTop: 4 },
  legend: { position: 'absolute', left: 10, bottom: 10, backgroundColor: 'rgba(255,255,255,0.95)', borderRadius: 10, padding: 10, borderWidth: 1, borderColor: C.border },
  legendItem: { flexDirection: 'row', alignItems: 'center', marginVertical: 2 },
  dot: { width: 12, height: 12, borderRadius: 6, marginRight: 8 },
  legendText: { color: C.text, fontSize: 13 },
});
