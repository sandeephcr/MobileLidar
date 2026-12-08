// Codegen spec: orbit viewer for saved .ply scans (ScanViews.kt → CloudHostView).
import type { ViewProps } from 'react-native';
import codegenNativeComponent from 'react-native/Libraries/Utilities/codegenNativeComponent';

export interface NativeProps extends ViewProps {
  /** Absolute path (or file:// URI) of a .ply written by the scanner. */
  source?: string;
  /** When true, taps pick points: two taps = one distance measurement. Dragging still rotates. */
  measureMode?: boolean;
  /** Label units on screen: 'm' (default) or 'cm'. Saved files always use metres. */
  units?: string;
  /** 'gold' (height-shaded gold) or 'objects' (segment the cloud and colour each object). */
  colorMode?: string;
}

export default codegenNativeComponent<NativeProps>('PointCloudView');
