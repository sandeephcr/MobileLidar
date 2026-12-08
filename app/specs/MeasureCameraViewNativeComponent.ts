// Codegen spec: native CameraX preview with the measurement overlay (MeasureCameraViewManager.kt).
import type { ViewProps } from 'react-native';
import codegenNativeComponent from 'react-native/Libraries/Utilities/codegenNativeComponent';

export interface NativeProps extends ViewProps {
  /** Camera runs only while true. */
  active?: boolean;
}

export default codegenNativeComponent<NativeProps>('MeasureCameraView');
