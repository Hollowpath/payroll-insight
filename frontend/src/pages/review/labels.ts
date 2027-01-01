import { monthName } from '../../months';
import type { ReviewAnswer, ReviewFinding, ReviewLanguage } from '../../types';
import { statusText } from '../PayrollPage';

const MALAY_MONTHS = ['Januari', 'Februari', 'Mac', 'April', 'Mei', 'Jun', 'Julai', 'Ogos', 'September', 'Oktober', 'November', 'Disember'];
const MALAY_STATUS: Record<string, string> = { DRAFT: 'Draf', SUBMITTED: 'Dihantar', APPROVED: 'Diluluskan', PAID: 'Dibayar', BLOCKED_UNSUPPORTED: 'Disekat (tidak disokong)' };

/** "February 2026" or "Februari 2026", spelled as the server spells it. */
export function reviewMonth(wageMonth: string, language: ReviewLanguage) {
  const match = /^(\d{4})-(0[1-9]|1[0-2])$/.exec(wageMonth);
  return language === 'ms' && match ? `${MALAY_MONTHS[Number(match[2]) - 1]} ${match[1]}` : monthName(wageMonth, true);
}

export const reviewStatus = (status: string | null, language: ReviewLanguage) =>
  language === 'ms' ? (status ? (MALAY_STATUS[status] ?? status) : 'Belum disediakan') : statusText(status);

/** The page's own words follow the answer language chosen on the page. */
export interface PageWords {
  back: (month: string) => string;
  title: string;
  intro: string;
  scopeHeading: string;
  runStatus: string;
  revision: string;
  serverDefault: string;
  revisionOption: (n: number, shown: boolean) => string;
  compareWith: string;
  previousPaid: (month: string, n: number) => string;
  noPreviousPaid: string;
  earlierRevision: (n: number) => string;
  namedRevision: (month: string, n: number | null) => string;
  answerLanguage: string;
  noPreviousMonth: string;
  noComparison: string;
  askHeading: string;
  suggestions: string;
  question: string;
  hint: (length: number, max: number) => string;
  ask: string;
  startNew: string;
  cancel: string;
  cancelled: string;
  investigating: string;
  asked: string;
  earlier: string;
  error: { retry: string; fallback: string };
}

export const PAGE: Record<ReviewLanguage, PageWords> = {
  en: {
    back: (month) => `Back to ${month} run`,
    title: 'AI Payroll Review',
    intro: 'Ask why pay changed, who contributed and what the saved evidence shows. Read-only: nothing here changes payroll.',
    scopeHeading: 'What is being investigated', runStatus: 'Run status', revision: 'Revision', serverDefault: 'Server default',
    revisionOption: (n, shown) => `Revision ${n}${shown ? ' (shown on the run page)' : ''}`,
    compareWith: 'Compare with',
    previousPaid: (month, n) => `Previous Paid month: ${month}, revision ${n}`,
    noPreviousPaid: 'No previous Paid month',
    earlierRevision: (n) => `Revision ${n} of this month`,
    namedRevision: (month, n) => `${month}, revision ${n}`,
    answerLanguage: 'Answer language',
    noPreviousMonth: 'No comparison with a previous month is available: there is no earlier Paid month. You can choose an earlier revision of this month.',
    noComparison: 'No comparison is available: there is no earlier Paid month and no earlier revision of this month.',
    askHeading: 'Ask about this run', suggestions: 'Suggested questions', question: 'Your question',
    hint: (length, max) => `Enter sends, Shift+Enter starts a new line. ${length}/${max} characters.`,
    ask: 'Ask', startNew: 'Start new investigation', cancel: 'Cancel', cancelled: 'Request cancelled.', investigating: 'Investigating',
    asked: 'You asked', earlier: 'Earlier in this investigation',
    error: { retry: 'Try again', fallback: 'Something went wrong.' },
  },
  ms: {
    back: (month) => `Kembali ke larian ${month}`,
    title: 'Semakan Gaji AI',
    intro: 'Tanya mengapa gaji berubah, siapa yang menyumbang dan apa yang ditunjukkan oleh bukti yang disimpan. Baca sahaja: tiada apa-apa di sini mengubah gaji.',
    scopeHeading: 'Perkara yang disiasat', runStatus: 'Status larian', revision: 'Semakan', serverDefault: 'Lalai pelayan',
    revisionOption: (n, shown) => `Semakan ${n}${shown ? ' (di halaman larian)' : ''}`,
    compareWith: 'Bandingkan dengan',
    previousPaid: (month, n) => `Bulan Dibayar sebelumnya: ${month}, semakan ${n}`,
    noPreviousPaid: 'Tiada bulan Dibayar sebelumnya',
    earlierRevision: (n) => `Semakan ${n} bagi bulan ini`,
    namedRevision: (month, n) => `${month}, semakan ${n}`,
    answerLanguage: 'Bahasa jawapan',
    noPreviousMonth: 'Tiada perbandingan dengan bulan sebelumnya: tiada bulan terdahulu yang Dibayar. Anda boleh memilih semakan yang lebih awal bagi bulan ini.',
    noComparison: 'Tiada perbandingan tersedia: tiada bulan terdahulu yang Dibayar dan tiada semakan yang lebih awal bagi bulan ini.',
    askHeading: 'Tanya tentang larian ini', suggestions: 'Soalan cadangan', question: 'Soalan anda',
    hint: (length, max) => `Enter untuk menghantar, Shift+Enter untuk baris baharu. ${length}/${max} aksara.`,
    ask: 'Tanya', startNew: 'Mulakan siasatan baharu', cancel: 'Batal', cancelled: 'Permintaan dibatalkan.', investigating: 'Sedang menyiasat',
    asked: 'Anda bertanya', earlier: 'Terdahulu dalam siasatan ini',
    error: { retry: 'Cuba lagi', fallback: 'Sesuatu tidak kena.' },
  },
};

/** The words of an answer follow the answer's own language. */
export interface AnswerWords {
  status: Record<ReviewAnswer['status'], string>;
  basis: Record<ReviewFinding['basis'], string>;
  presence: Record<ReviewAnswer['contributors'][number]['presence'], string>;
  comparedWith: string;
  about: string;
  contributors: string;
  employee: string;
  presenceHead: string;
  state: string;
  gross: string;
  deductions: string;
  net: string;
  findings: string;
  reconciliation: string;
  showNumbers: string;
  figure: string;
  base: string;
  selected: string;
  change: string;
  residual: string;
  reconciles: string;
  notReconciles: string;
  stillNeeded: string;
  followUps: string;
  details: string;
  askOwn: string;
  evidence: string;
  revision: string;
  notAvailable: string;
  table: { name: string; scrolls: string; hint: string };
}

export const WORDS: Record<ReviewLanguage, AnswerWords> = {
  en: {
    status: { ANSWERED: 'Answered', NEEDS_CLARIFICATION: 'Needs clarification', UNAVAILABLE: 'Not available', UNSUPPORTED_QUESTION: 'Question not supported' },
    basis: { PERSISTED: 'Saved record', DERIVED: 'Calculated', INFERRED: 'Inference', UNAVAILABLE: 'Not available' },
    presence: { BOTH: 'In both', ONLY_SELECTED: 'Only in selected', ONLY_BASE: 'Only in comparison' },
    comparedWith: 'Comparison', about: 'About', contributors: 'Who contributed', employee: 'Employee', presenceHead: 'Presence', state: 'State',
    gross: 'Gross change', deductions: 'Deductions change', net: 'Net change', findings: 'Findings', reconciliation: 'Reconciliation',
    showNumbers: 'Numerical reconciliation', figure: 'Figure', base: 'Comparison', selected: 'Selected', change: 'Change', residual: 'Unexplained residual',
    reconciles: 'Reconciles', notReconciles: 'Does not reconcile', stillNeeded: 'Still needs investigation', followUps: 'Follow-up questions', details: 'Show evidence and calculations', askOwn: 'Type another question',
    evidence: 'Evidence', revision: 'revision', notAvailable: 'Not available',
    table: { name: 'Table', scrolls: 'scrolls sideways', hint: 'This table is wider than the screen. Scroll sideways, or focus it and use the arrow keys, to see every column.' },
  },
  ms: {
    status: { ANSWERED: 'Dijawab', NEEDS_CLARIFICATION: 'Perlu penjelasan', UNAVAILABLE: 'Tidak tersedia', UNSUPPORTED_QUESTION: 'Soalan tidak disokong' },
    basis: { PERSISTED: 'Rekod disimpan', DERIVED: 'Dikira', INFERRED: 'Inferens', UNAVAILABLE: 'Tidak tersedia' },
    presence: { BOTH: 'Dalam kedua-duanya', ONLY_SELECTED: 'Hanya dalam pilihan', ONLY_BASE: 'Hanya dalam perbandingan' },
    comparedWith: 'Perbandingan', about: 'Mengenai', contributors: 'Siapa yang menyumbang', employee: 'Pekerja', presenceHead: 'Kehadiran', state: 'Keadaan',
    gross: 'Perubahan gaji kasar', deductions: 'Perubahan potongan', net: 'Perubahan gaji bersih', findings: 'Penemuan', reconciliation: 'Penyesuaian',
    showNumbers: 'Penyesuaian angka', figure: 'Angka', base: 'Perbandingan', selected: 'Pilihan', change: 'Perubahan', residual: 'Baki tidak dijelaskan',
    reconciles: 'Sepadan', notReconciles: 'Tidak sepadan', stillNeeded: 'Masih perlu disiasat', followUps: 'Soalan susulan', details: 'Tunjukkan bukti dan pengiraan', askOwn: 'Taip soalan lain',
    evidence: 'Bukti', revision: 'semakan', notAvailable: 'Tidak tersedia',
    table: { name: 'Jadual', scrolls: 'boleh ditatal ke sisi', hint: 'Jadual ini lebih lebar daripada skrin. Tatal ke sisi, atau fokus padanya dan gunakan kekunci anak panah, untuk melihat setiap lajur.' },
  },
};
