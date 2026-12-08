import { Alert, FlatList, Image, Pressable, StyleSheet, Text, View } from 'react-native';
import { Button, RiskBadge, formatTilt } from '../components/ui';
import { DEFECTS } from '../lib/config';
import { deleteRecord, shareExport } from '../store';
import { C } from '../theme';

export default function RecordsScreen({ records, onChange }) {
  const exportAs = async (fmt) => {
    if (!records.length) return Alert.alert('Nothing to export yet');
    try {
      await shareExport(records, fmt);
    } catch (e) {
      Alert.alert('Export failed', String(e?.message ?? e));
    }
  };

  const confirmDelete = (r) =>
    Alert.alert(`Delete ${r.poleId}?`, 'This removes the record and its photos from this phone.', [
      { text: 'Cancel', style: 'cancel' },
      { text: 'Delete', style: 'destructive', onPress: async () => onChange(await deleteRecord(r.id)) },
    ]);

  return (
    <View style={styles.screen}>
      <View style={styles.bar}>
        <Button kind="secondary" title="Export CSV" onPress={() => exportAs('csv')} />
        <Button kind="secondary" title="Export GeoJSON" onPress={() => exportAs('geojson')} />
      </View>
      <FlatList
        data={records}
        keyExtractor={(r) => r.id}
        contentContainerStyle={{ padding: 12, paddingTop: 0 }}
        ListEmptyComponent={<Text style={styles.empty}>No inspections yet. Records are stored on this phone and work offline.</Text>}
        renderItem={({ item: r }) => (
          <Pressable onLongPress={() => confirmDelete(r)} style={styles.card}>
            {r.views[0] && <Image source={{ uri: r.views[0].photoUri }} style={styles.thumb} />}
            <View style={styles.body}>
              <View style={styles.rowBetween}>
                <Text style={styles.id}>{r.poleId}</Text>
                <RiskBadge risk={r.risk} />
              </View>
              <Text style={styles.line}>
                Tilt {formatTilt(r.tiltDeg)} {r.tiltMethod === 'single-view' ? '(1 view)' : ''} · {r.poleType}
              </Text>
              {r.defects.length > 0 && (
                <Text style={styles.line} numberOfLines={2}>
                  {r.defects.map((id) => DEFECTS.find((d) => d.id === id)?.label ?? id).join(', ')}
                </Text>
              )}
              <Text style={styles.meta}>
                {new Date(r.createdAt).toLocaleString()} · {r.location ? `±${r.location.accuracy?.toFixed(0)} m` : 'no GPS'}
              </Text>
            </View>
          </Pressable>
        )}
      />
      {records.length > 0 && <Text style={styles.hint}>Long-press a record to delete it</Text>}
    </View>
  );
}

const styles = StyleSheet.create({
  screen: { flex: 1, backgroundColor: C.bg },
  bar: { flexDirection: 'row', gap: 10, padding: 12 },
  empty: { color: C.muted, textAlign: 'center', marginTop: 40, paddingHorizontal: 24 },
  card: { flexDirection: 'row', backgroundColor: C.card, borderRadius: 12, borderWidth: 1, borderColor: C.border, marginBottom: 10, overflow: 'hidden' },
  thumb: { width: 76, backgroundColor: '#000' },
  body: { flex: 1, padding: 10 },
  rowBetween: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center' },
  id: { fontSize: 16, fontWeight: '800', color: C.text },
  line: { color: C.text, marginTop: 3 },
  meta: { color: C.muted, fontSize: 12, marginTop: 4 },
  hint: { color: C.muted, fontSize: 12, textAlign: 'center', paddingBottom: 8 },
});
