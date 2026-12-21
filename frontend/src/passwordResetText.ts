/**
 * The one wording for the Administrator-started password reset, shared by every screen that describes it so they cannot drift apart.
 * Why it says "newest": the provider sends a code when the Admin starts the reset, and its own sign-in page can send another when the
 * person next signs in. Which earlier code stops working has NOT been verified against the provider, so the text promises nothing about
 * it: it only tells the person which email to use.
 */
export const RESET_ADMIN_STARTED =
  'Password reset started. The sign-in provider emails a code to the person’s verified address. When they next sign in, the sign-in page may ask them to reset their password and send a second code. They should use the newest email; an earlier code may no longer work.';

export const RESET_SIGN_IN_HELP =
  'Told to reset your password? Use the code from the newest email. An earlier code may no longer work.';
