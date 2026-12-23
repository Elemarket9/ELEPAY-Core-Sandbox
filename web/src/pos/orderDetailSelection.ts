/** Each modal opening is distinct, even when reopening the same order. */
export function beginOrderDetail(scope: { current: number }): () => boolean {
  const attempt = ++scope.current;
  return () => scope.current === attempt;
}
