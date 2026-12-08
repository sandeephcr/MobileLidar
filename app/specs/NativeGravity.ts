// Codegen spec for the app's own gravity-sensor Turbo Native Module (Android: GravityModule.kt).
// Values are m/s² in the device frame; when the phone is upright in portrait, y ≈ +9.81.
import type { TurboModule } from 'react-native';
import { TurboModuleRegistry } from 'react-native';

export interface Spec extends TurboModule {
  isAvailable(): boolean;
  start(): void;
  stop(): void;
  /** Latest reading as [x, y, z], or [] if no reading has arrived yet. */
  read(): Array<number>;
}

export default TurboModuleRegistry.get<Spec>('NativeGravity');
