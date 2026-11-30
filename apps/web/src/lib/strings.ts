/** Removes a run of trailing characters without repeated regex backtracking. */
export function trimEndCharacters(value: string, characters: string): string {
  let end = value.length;
  while (end > 0 && characters.includes(value[end - 1])) end--;
  return value.slice(0, end);
}

export function trimCharacters(value: string, characters: string): string {
  let start = 0;
  while (start < value.length && characters.includes(value[start])) start++;
  return trimEndCharacters(value.slice(start), characters);
}
