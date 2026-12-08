// Hook for automatic defect detection.
//
// Prototype: returns no suggestions — the field worker ticks defects manually, and every saved
// record (photo + human labels) becomes training data. Swap this for an on-device model
// (e.g. a small TFLite / ONNX detector) or a server call once a labelled dataset exists.
//
// Must resolve to an array of DEFECTS ids from config.js, e.g. ['rust', 'vegetation'].
export async function suggestDefects(_photoBlob) {
  return [];
}
