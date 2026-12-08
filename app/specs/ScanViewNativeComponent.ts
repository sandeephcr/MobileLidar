// Codegen spec: live ARCore camera + growing point cloud (ScanViews.kt → ScanHostView).
import type { ViewProps } from 'react-native';
import codegenNativeComponent from 'react-native/Libraries/Utilities/codegenNativeComponent';

export interface NativeProps extends ViewProps {
  active?: boolean;
}

export default codegenNativeComponent<NativeProps>('ScanView');
