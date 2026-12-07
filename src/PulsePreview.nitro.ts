import type {
  HybridView,
  HybridViewMethods,
  HybridViewProps,
} from 'react-native-nitro-modules';
import type { MergeClip, MergeOptions } from './PulseEditor.nitro';

/** What the preview is showing: the timeline's length once it's loaded, or why it couldn't. */
export interface PreviewStatus {
  /** The timeline's length in ms (0 while loading or empty). */
  durationMs: number;
  /** Where each clip starts on the timeline in ms, in `clips` order (empty while loading or on an
   * error). A clip ends where the next starts, the last at `durationMs`. Take clip positions from
   * here, not from probed lengths: an untrimmed clip ends at its video track's end on iOS and at
   * the file's end on Android, so a recording whose audio runs longer differs by that gap. */
  clipStartsMs: number[];
  /** True once the first frame of the current timeline is on screen. */
  ready: boolean;
  /** Set when the timeline couldn't be loaded or played. */
  error?: string;
}

/** Timings of the preview's last operations, in ms (-1 when there hasn't been one). For tests. */
export interface PreviewStats {
  /** New timeline → its first frame on screen. */
  firstFrameMs: number;
  /** Last seek request → its frame on screen. */
  lastSeekMs: number;
  /** Last timeline change (an edit) → the changed frame on screen. */
  lastSwapMs: number;
  /** Frames shown and frames dropped since the timeline was set. */
  framesShown: number;
  framesDropped: number;
}

/** A completed microphone take. Times use the native player's timeline and input host clock. */
export interface VoiceoverTake {
  uri: string;
  startMs: number;
  endMs: number;
  /** Length of the source recording; sourceStartMs trims capture before the timeline anchor. */
  durationMs: number;
  sourceStartMs: number;
  /** Native command to first displayed moving frame (-1 if none). */
  pressToPlaybackMs: number;
  /** Native command to first included input sample's host timestamp. */
  pressToCaptureMs: number;
  /** Captured sample duration minus the paused player's timeline duration. */
  stopAlignmentMs: number;
  /** Input sample clock vs the scheduled video clock; not an acoustic measurement. */
  audioVideoOffsetMs: number;
}

export interface PulsePreviewProps extends HybridViewProps {
  /** The draft's clips, in order, with their edits (as `merge` takes them). */
  clips: MergeClip[];
  /** The options the draft will be merged with: the preview shows what that merge would make
   * (its canvas, frame rate, and which clips it copies or renders). It draws at the view's size. */
  options: MergeOptions;
  /** The timeline time on screen in ms and whether it's playing: about 12 times a second while
   * playing, and after every seek, play and pause. */
  onTime: (timeMs: number, playing: boolean) => void;
  /** Loading, ready, the timeline's length, errors. */
  onStatus: (status: PreviewStatus) => void;
}

export interface PulsePreviewMethods extends HybridViewMethods {
  /** Request permission and warm the microphone before enabling push-to-talk. */
  prepareVoiceover(): Promise<void>;
  /** Start prepared capture and video playback using one native host-clock anchor.
   * If allowEndOverrun, retain microphone audio past the last frame until Stop or release.
   * With holdPicture, keep the current frame paused and record until release on the input
   * clock. The take begins at the paused position and may extend past the timeline end. */
  startVoiceover(
    allowEndOverrun?: boolean,
    holdPicture?: boolean
  ): Promise<number>;
  /** Pause video and finish one take. Repeated calls return the same completed take. */
  stopVoiceover(): Promise<VoiceoverTake>;
  /** Discard an unfinished take and release microphone/session resources. */
  cancelVoiceover(): void;
  play(): void;
  pause(): void;
  /** Show the frame at `timeMs` on the timeline. Resolves with that frame's time once it's on
   * screen; a newer seek replaces a pending one (which then resolves with the newer frame). */
  seek(timeMs: number): Promise<number>;
  /** Faster, approximate seeks while the person drags; turn it off when they let go. */
  setScrubbing(scrubbing: boolean): void;
  /** The frame on screen as a JPEG file (`file://` URI). For tests. */
  snapshot(): Promise<string>;
  /** Timings of the last operations. For tests. */
  stats(): PreviewStats;
}

/** A native view that plays a draft's clips, edits applied, as `merge` would export them. */
export type PulsePreview = HybridView<PulsePreviewProps, PulsePreviewMethods>;
