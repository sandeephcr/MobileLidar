import { useEffect, useState } from 'react';
import { Pressable, StatusBar, StyleSheet, Text, View } from 'react-native';

import { SafeAreaProvider, useSafeAreaInsets } from 'react-native-safe-area-context';
import InspectScreen from './src/screens/InspectScreen';
import MapScreen from './src/screens/MapScreen';
import RecordsScreen from './src/screens/RecordsScreen';
import VideoMeasureScreen from './src/screens/VideoMeasureScreen';
import ScanScreen from './src/screens/ScanScreen';
import { loadRecords } from './src/store';
import { C } from './src/theme';

const TABS = [
  { key: 'inspect', label: 'Inspect' },
  { key: 'video', label: 'Video' },
  { key: '3d', label: '3D' },
  { key: 'map', label: 'Map' },
  { key: 'records', label: 'Records' },
];

function Shell() {
  const insets = useSafeAreaInsets();
  const [tab, setTab] = useState('inspect');
  const [records, setRecords] = useState([]);

  useEffect(() => {
    loadRecords().then(setRecords).catch(() => setRecords([]));
  }, []);

  return (
    <View style={[styles.root, { paddingTop: insets.top }]}>
      <StatusBar barStyle="dark-content" />
      <View style={styles.header}>
        <Text style={styles.brand}>PoleCheck</Text>
        <Text style={styles.sub}>{records.length} logged</Text>
      </View>
      <View style={styles.body}>
        {/* Inspect stays mounted so an in-progress inspection survives tab switches. */}
        <View style={[styles.fill, tab !== 'inspect' && styles.hidden]}>
          <InspectScreen onSaved={setRecords} visible={tab === 'inspect'} />
        </View>
        {tab === 'video' && <VideoMeasureScreen active />}
        {tab === '3d' && <ScanScreen active />}
        {tab === 'map' && <MapScreen records={records} />}
        {tab === 'records' && <RecordsScreen records={records} onChange={setRecords} />}
      </View>
      <View style={[styles.tabs, { paddingBottom: Math.max(insets.bottom, 8) }]}>
        {TABS.map((t) => (
          <Pressable key={t.key} onPress={() => setTab(t.key)} style={styles.tab}>
            <Text style={[styles.tabText, tab === t.key && styles.tabActive]}>
              {t.label}{t.key === 'records' && records.length ? ` (${records.length})` : ''}
            </Text>
          </Pressable>
        ))}
      </View>
    </View>
  );
}

export default function App() {
  return (
    <SafeAreaProvider>
      <Shell />
    </SafeAreaProvider>
  );
}

const styles = StyleSheet.create({
  root: { flex: 1, backgroundColor: C.bg },
  header: { flexDirection: 'row', alignItems: 'baseline', justifyContent: 'space-between', paddingHorizontal: 16, paddingVertical: 10, backgroundColor: C.card, borderBottomWidth: 1, borderColor: C.border },
  brand: { fontSize: 20, fontWeight: '800', color: C.text },
  sub: { color: C.muted },
  body: { flex: 1 },
  fill: { flex: 1 },
  hidden: { display: 'none' },
  tabs: { flexDirection: 'row', backgroundColor: C.card, borderTopWidth: 1, borderColor: C.border, paddingTop: 8 },
  tab: { flex: 1, alignItems: 'center', paddingVertical: 6 },
  tabText: { fontSize: 15, color: C.muted, fontWeight: '600' },
  tabActive: { color: C.primary },
});
