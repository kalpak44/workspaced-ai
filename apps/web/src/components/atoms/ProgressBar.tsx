interface Props {
  readonly label: string;
  readonly value: number;
  readonly max: number;
  readonly min?: number;
  readonly valueText?: string;
  readonly className: string;
}

/** Native progress semantics, with the same rounded track in each browser. */
export function ProgressBar({ label, value, max, min = 0, valueText, className }: Props) {
  return <progress aria-label={label} value={value} max={max} aria-valuemin={min}
    aria-valuemax={max} aria-valuenow={value} aria-valuetext={valueText}
    className={`block w-full appearance-none overflow-hidden border-0 [&::-webkit-progress-bar]:rounded-[inherit] [&::-webkit-progress-bar]:bg-transparent [&::-webkit-progress-value]:rounded-[inherit] [&::-webkit-progress-value]:bg-current [&::-moz-progress-bar]:rounded-[inherit] [&::-moz-progress-bar]:bg-current ${className}`} />;
}
