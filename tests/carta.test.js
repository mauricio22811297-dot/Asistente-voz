const test = require('node:test');
const assert = require('node:assert');
const A = require('../astronomy.min.js');
const C = require('../carta.js');

test('posiciones conocidas: 1/1/2000 12:00 UTC', () => {
  const r = C.calcular(A, { utc: new Date('2000-01-01T12:00:00Z'), horaConocida: false });
  const sol = r.planetas.find(p => p.astro === 'Sol'), luna = r.planetas.find(p => p.astro === 'Luna');
  assert.equal(sol.signo, 'Capricornio'); assert.equal(sol.grados, 10);
  assert.equal(luna.signo, 'Escorpio'); assert.equal(luna.grados, 13);
  assert.equal(r.ascendente, undefined);
});

test('hora local de Argentina a UTC (con el horario de verano de esa época)', () => {
  assert.equal(C.aUTC('2026-12-30', '13:10', 'America/Argentina/Buenos_Aires').toISOString(), '2026-12-30T16:10:00.000Z');
  // Enero 2008: Argentina tenía horario de verano (UTC-2)
  assert.equal(C.aUTC('2008-01-15', '10:00', 'America/Argentina/Buenos_Aires').toISOString(), '2008-01-15T12:00:00.000Z');
});

test('ascendente: en el ecuador con Aries en el medio cielo, asciende Cáncer 0°', () => {
  // Se busca un momento con tiempo sidéreo 0 h en Greenwich
  let utc = new Date('2000-03-20T00:00:00Z');
  for (let i = 0; i < 1440; i++) { const s = A.SiderealTime(A.MakeTime(utc)); if (s < 0.02 || s > 23.98) break; utc = new Date(utc.getTime() + 60000); }
  const r = C.calcular(A, { utc, lat: 0, lon: 0 });
  assert.ok(r.ascendente.signo === 'Cáncer' || (r.ascendente.signo === 'Géminis' && r.ascendente.grados === 29));
  assert.ok(r.medio_cielo.signo === 'Aries' || r.medio_cielo.signo === 'Piscis');
});
