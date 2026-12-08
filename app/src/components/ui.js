import { Pressable, StyleSheet, Text, View } from 'react-native';
import { RISK } from '../lib/config';
import { C } from '../theme';

export function Button({ title, onPress, kind = 'primary', disabled, style }) {
  const primary = kind === 'primary';
  return (
    <Pressable
      onPress={onPress}
      disabled={disabled}
      style={({ pressed }) => [
        s.btn,
        primary ? s.btnPrimary : s.btnSecondary,
        (pressed || disabled) && { opacity: disabled ? 0.4 : 0.75 },
        style,
      ]}
    >
      <Text style={[s.btnText, { color: primary ? C.primaryText : C.text }]}>{title}</Text>
    </Pressable>
  );
}

export function Chip({ label, selected, onPress, color = C.primary }) {
  return (
    <Pressable onPress={onPress} style={[s.chip, selected && { backgroundColor: color, borderColor: color }]}>
      <Text style={[s.chipText, selected && { color: '#fff' }]}>{label}</Text>
    </Pressable>
  );
}

export function RiskBadge({ risk }) {
  const r = RISK[risk] ?? RISK.unknown;
  return (
    <View style={[s.badge, { backgroundColor: r.color }]}>
      <Text style={s.badgeText}>{r.label}</Text>
    </View>
  );
}

export const formatTilt = (t) => (t == null ? '—' : `${Math.abs(t).toFixed(1)}°`);

const s = StyleSheet.create({
  btn: { paddingVertical: 14, paddingHorizontal: 16, borderRadius: 10, alignItems: 'center', justifyContent: 'center', flexGrow: 1 },
  btnPrimary: { backgroundColor: C.primary },
  btnSecondary: { backgroundColor: C.card, borderWidth: 1, borderColor: C.border },
  btnText: { fontSize: 16, fontWeight: '600' },
  chip: { paddingVertical: 8, paddingHorizontal: 12, borderRadius: 18, borderWidth: 1, borderColor: C.border, backgroundColor: C.card, marginRight: 8, marginBottom: 8 },
  chipText: { fontSize: 14, color: C.text },
  badge: { alignSelf: 'flex-start', paddingVertical: 3, paddingHorizontal: 9, borderRadius: 10 },
  badgeText: { color: '#fff', fontWeight: '700', fontSize: 12 },
});
