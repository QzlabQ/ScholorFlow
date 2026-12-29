import type { ButtonHTMLAttributes, ReactNode, Ref } from 'react'

type ButtonProps = ButtonHTMLAttributes<HTMLButtonElement> & {
  children: ReactNode
  loading?: boolean
  ref?: Ref<HTMLButtonElement>
  variant?: 'primary' | 'secondary' | 'danger' | 'text'
}

const variants = {
  primary: 'border-transparent bg-primary text-white hover:bg-(--primary-hover)',
  secondary: 'border-line bg-surface text-ink hover:bg-(--primary-soft)',
  danger: 'border-danger bg-surface text-danger hover:bg-red-50',
  text: 'border-transparent bg-transparent text-primary hover:bg-(--primary-soft)',
}

export function Button({
  children,
  className = '',
  disabled,
  loading = false,
  onClick,
  ref,
  type = 'button',
  variant = 'primary',
  ...props
}: ButtonProps) {
  return (
    <button
      {...props}
      onClick={(event) => {
        // WebKit 点击按钮时可能保留原焦点。弹窗打开前先让它记住触发按钮。
        if (props['aria-haspopup'] === 'dialog') event.currentTarget.focus()
        onClick?.(event)
      }}
      aria-busy={loading || undefined}
      className={`inline-flex min-h-9 items-center justify-center gap-2 rounded-(--radius-sm) border px-4 font-semibold transition-colors disabled:cursor-not-allowed disabled:opacity-55 ${variants[variant]} ${className}`}
      disabled={disabled || loading}
      ref={ref}
      type={type}
    >
      {loading && (
        <span
          aria-hidden="true"
          className="size-4 animate-spin rounded-full border-2 border-current border-r-transparent motion-reduce:animate-none"
        />
      )}
      {children}
    </button>
  )
}
