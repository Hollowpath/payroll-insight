import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { DefinitionList } from './components';

// jsdom does not lay anything out (and these tests run with CSS off), so the layout itself is reviewed in screenshots. What is held here is the
// scoping: the My profile layout is opt-in through a class, so payroll and the other detail views, which use the same list, keep their layout.
describe('My profile layout is opt-in', () => {
  it('DefinitionList keeps the plain "details" class unless a page asks for the profile layout', () => {
    const { container } = render(<DefinitionList items={[['Name', 'A']]} />);
    expect(container.querySelector('dl')?.className).toBe('details');
  });

  it('adds only the profile modifier when a page asks for it, and still renders every label and value (the email stays ordinary text)', () => {
    const { container } = render(
      <DefinitionList
        className="details--profile"
        items={[['Name', 'Synthetic Employee'], ['Login email', <span className="wrap-value" key="e">employee.a@example.invalid</span>], ['Phone', null]]}
      />,
    );
    expect(container.querySelector('dl')?.className).toBe('details details--profile');
    expect(screen.getByText('Login email')).toBeInTheDocument();
    expect(screen.getByText('employee.a@example.invalid').closest('dd')).toHaveTextContent('employee.a@example.invalid');
    expect(screen.getByText('Phone').closest('div')).toHaveTextContent('—');
  });
});
