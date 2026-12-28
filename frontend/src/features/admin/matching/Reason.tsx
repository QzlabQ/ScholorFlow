export function Reason({
  label,
  value,
  onChange,
}: {
  label: string
  value: string
  onChange: (value: string) => void
}) {
  return (
    <label className="grid gap-2 text-sm">
      <span className="font-semibold">{label}</span>
      <textarea
        className="min-h-20 rounded-(--radius-sm) border border-line bg-surface p-3"
        required
        aria-label={label}
        value={value}
        maxLength={2000}
        placeholder="请说明判断依据，最多 2000 字"
        onChange={(event) => onChange(event.target.value)}
      />
    </label>
  )
}
