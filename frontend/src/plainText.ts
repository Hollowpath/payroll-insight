/**
 * Presentation-only clean-up of the payroll messages that cite internal decision codes. Only the payroll message displays call this; anything a person typed (a note, a reason) is never passed through it. The server's payroll messages cite internal decision codes such as
 * "(D-81, D-84)"; a person using the product should read plain language, so the codes are dropped from what is displayed. Nothing
 * is changed on the server or in what is saved.
 */
export function plainText(text: string): string {
  if (!/\bD-\d+\b/.test(text)) return text;
  return text
    .replace(/\s*\(\s*D-\d+(?:\s*,\s*D-\d+)*\s*\)/g, '') // "(D-81, D-84)"
    .replace(/\bD-\d+:\s*/g, '') // "D-69: the year must..."
    .replace(/\b(?:the )?D-\d+ rules\b/g, 'the payroll rules')
    .replace(/\s*,?\s*(?:blocked earlier )?by D-\d+/g, '')
    .replace(/\s*\([^()]*\bD-\d+\b[^()]*\)/g, '') // any other parenthetical that cites a code
    .replace(/\bD-\d+\b/g, 'a payroll rule');
}
