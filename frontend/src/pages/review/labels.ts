import type { ReviewAnswer, ReviewFinding, ReviewLanguage } from '../../types';

/** The words of an answer follow the answer's own language; the rest of the screen stays in English. */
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
  evidence: string;
  revision: string;
  notAvailable: string;
}

export const WORDS: Record<ReviewLanguage, AnswerWords> = {
  en: {
    status: { ANSWERED: 'Answered', NEEDS_CLARIFICATION: 'Needs clarification', UNAVAILABLE: 'Not available', UNSUPPORTED_QUESTION: 'Question not supported' },
    basis: { PERSISTED: 'Saved record', DERIVED: 'Calculated', INFERRED: 'Inference', UNAVAILABLE: 'Not available' },
    presence: { BOTH: 'In both', ONLY_SELECTED: 'Only in selected', ONLY_BASE: 'Only in comparison' },
    comparedWith: 'Comparison', about: 'About', contributors: 'Who contributed', employee: 'Employee', presenceHead: 'Presence', state: 'State',
    gross: 'Gross change', deductions: 'Deductions change', net: 'Net change', findings: 'Findings', reconciliation: 'Reconciliation',
    showNumbers: 'Numerical reconciliation', figure: 'Figure', base: 'Comparison', selected: 'Selected', change: 'Change', residual: 'Unexplained residual',
    reconciles: 'Reconciles', notReconciles: 'Does not reconcile', stillNeeded: 'Still needs investigation', followUps: 'Follow-up questions',
    evidence: 'Evidence', revision: 'revision', notAvailable: 'Not available',
  },
  ms: {
    status: { ANSWERED: 'Dijawab', NEEDS_CLARIFICATION: 'Perlu penjelasan', UNAVAILABLE: 'Tidak tersedia', UNSUPPORTED_QUESTION: 'Soalan tidak disokong' },
    basis: { PERSISTED: 'Rekod disimpan', DERIVED: 'Dikira', INFERRED: 'Inferens', UNAVAILABLE: 'Tidak tersedia' },
    presence: { BOTH: 'Dalam kedua-duanya', ONLY_SELECTED: 'Hanya dalam pilihan', ONLY_BASE: 'Hanya dalam perbandingan' },
    comparedWith: 'Perbandingan', about: 'Mengenai', contributors: 'Siapa yang menyumbang', employee: 'Pekerja', presenceHead: 'Kehadiran', state: 'Keadaan',
    gross: 'Perubahan gaji kasar', deductions: 'Perubahan potongan', net: 'Perubahan gaji bersih', findings: 'Penemuan', reconciliation: 'Penyesuaian',
    showNumbers: 'Penyesuaian angka', figure: 'Angka', base: 'Perbandingan', selected: 'Pilihan', change: 'Perubahan', residual: 'Baki tidak dijelaskan',
    reconciles: 'Sepadan', notReconciles: 'Tidak sepadan', stillNeeded: 'Masih perlu disiasat', followUps: 'Soalan susulan',
    evidence: 'Bukti', revision: 'semakan', notAvailable: 'Tidak tersedia',
  },
};
