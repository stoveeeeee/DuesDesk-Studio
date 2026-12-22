// Draws GreekBill's "Member Roster - Billing View" as a PDF, with made-up people. Words sit where GreekBill prints them.
const LEFTS = [57, 101, 145, 189, 233, 300, 344, 397, 441];
const HEADER = ['Last Name', 'First Name', 'Member ID', 'Status', 'Member Type', 'Pending Charge', 'Payment Plan', 'Current Balance', 'Total Balance'];

/** people: [{ last, first, id, balance, status, type }]; balance in dollars, below 0 for a credit. */
function rosterPdf(people) {
    const money = value => (value < 0 ? '($' : '$') + Math.abs(value).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) + (value < 0 ? ')' : '');
    const words = [];
    const write = (x, y, text) => words.push(`BT /F1 4 Tf ${x} ${842 - y} Td (${text.replace(/([()\\])/g, '\\$1')}) Tj ET`);
    HEADER.forEach((label, i) => write(LEFTS[i], 69, label));
    let y = 85;
    for (const p of people) {
        [p.last.toUpperCase(), p.first.toUpperCase(), p.id, p.status || 'Member', p.type || 'Member'].forEach((text, i) => write(LEFTS[i], y, text));
        write(312, y, '$0.00');
        write(405, y, money(p.balance));
        write(449, y, money(p.balance));
        y += 12;
    }
    const total = people.reduce((sum, p) => sum + p.balance, 0);
    write(57, y, 'Total:');
    write(312, y, '$0.00');
    write(405, y, money(total));
    write(449, y, money(total));
    write(57, y + 14, 'Exported on: 12/22/2026');
    const stream = words.join('\n');
    const objects = ['<< /Type /Catalog /Pages 2 0 R >>', '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
        '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] /Contents 4 0 R /Resources << /Font << /F1 5 0 R >> >> >>',
        `<< /Length ${stream.length} >>\nstream\n${stream}\nendstream`, '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>'];
    let out = '%PDF-1.4\n';
    const at = objects.map((body, i) => { const start = out.length; out += `${i + 1} 0 obj\n${body}\nendobj\n`; return start; });
    const xref = out.length;
    out += `xref\n0 ${objects.length + 1}\n0000000000 65535 f \n` + at.map(n => String(n).padStart(10, '0') + ' 00000 n \n').join('')
        + `trailer\n<< /Size ${objects.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`;
    return Buffer.from(out, 'latin1');
}
module.exports = { rosterPdf };
