/*
 * Carta natal: posiciones reales de los planetas (Astronomy Engine, MIT, https://github.com/cosinekitty/astronomy)
 * en el momento y el lugar de nacimiento. Zodíaco tropical, como la astrología occidental.
 * Anda en el navegador (window.Carta) y en Node (require) para las pruebas.
 */
(function (raiz) {
  const SIGNOS = ['Aries', 'Tauro', 'Géminis', 'Cáncer', 'Leo', 'Virgo', 'Libra', 'Escorpio', 'Sagitario', 'Capricornio', 'Acuario', 'Piscis'];
  const ELEMENTO = ['fuego', 'tierra', 'aire', 'agua'];
  const rad = g => g * Math.PI / 180, grad = r => r * 180 / Math.PI;
  const norm = g => ((g % 360) + 360) % 360;

  function enSigno(lon) {
    const l = norm(lon), i = Math.floor(l / 30), g = l - i * 30;
    return { signo: SIGNOS[i], grados: Math.floor(g), minutos: Math.floor((g - Math.floor(g)) * 60), elemento: ELEMENTO[i % 4], longitud: Math.round(l * 100) / 100 };
  }

  /** Hora local de un lugar (zona IANA, ej. America/Argentina/Buenos_Aires) → Date en UTC, con el horario de verano de ESA fecha. */
  function aUTC(fecha, hora, zona) {
    const [a, m, d] = fecha.split('-').map(Number), [h, mi] = (hora || '12:00').split(':').map(Number);
    let t = Date.UTC(a, m - 1, d, h, mi);
    for (let i = 0; i < 3; i++) {   // se ajusta con el desfasaje que tenía la zona en ese momento
      const p = new Intl.DateTimeFormat('en-US', { timeZone: zona, hourCycle: 'h23', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
        .formatToParts(new Date(t)).reduce((o, x) => (o[x.type] = x.value, o), {});
      const visto = Date.UTC(+p.year, +p.month - 1, +p.day, +p.hour % 24, +p.minute);
      t += Date.UTC(a, m - 1, d, h, mi) - visto;
    }
    return new Date(t);
  }

  function calcular(A, { utc, lat, lon, horaConocida = true }) {
    const t = A.MakeTime(utc), t2 = A.MakeTime(new Date(utc.getTime() + 86400000));
    const lonDe = (cuerpo, tt) => {
      if (cuerpo === 'Sun') return A.SunPosition(tt).elon;
      if (cuerpo === 'Moon') return A.EclipticGeoMoon(tt).lon;
      return A.Ecliptic(A.GeoVector(A.Body[cuerpo], tt, true)).elon;
    };
    const NOMBRES = { Sun: 'Sol', Moon: 'Luna', Mercury: 'Mercurio', Venus: 'Venus', Mars: 'Marte', Jupiter: 'Júpiter', Saturn: 'Saturno', Uranus: 'Urano', Neptune: 'Neptuno', Pluto: 'Plutón' };
    const planetas = Object.keys(NOMBRES).map(c => {
      const l = lonDe(c, t), avance = norm(lonDe(c, t2) - l);
      return Object.assign({ astro: NOMBRES[c] }, enSigno(l), (c !== 'Sun' && c !== 'Moon' && avance > 180) ? { retrogrado: true } : {});
    });
    const r = { planetas };
    if (horaConocida && Number.isFinite(lat) && Number.isFinite(lon)) {
      // Ascendente y Medio Cielo: tiempo sidéreo del lugar y oblicuidad de la eclíptica
      const T = t.tt / 36525;
      const e = rad(23.4392911 - 0.0130042 * T);
      const ramc = rad(norm(A.SiderealTime(t) * 15 + lon));
      const asc = norm(grad(Math.atan2(Math.cos(ramc), -(Math.sin(ramc) * Math.cos(e) + Math.tan(rad(lat)) * Math.sin(e)))));
      const mc = norm(grad(Math.atan2(Math.sin(ramc), Math.cos(ramc) * Math.cos(e))));
      r.ascendente = enSigno(asc);
      r.medio_cielo = enSigno(mc);
      // Casas iguales desde el ascendente (sencillas y estables en cualquier latitud)
      r.planetas.forEach(p => { p.casa = Math.floor(norm(p.longitud - asc) / 30) + 1; });
    }
    return r;
  }

  const api = { SIGNOS, enSigno, aUTC, calcular };
  if (typeof module !== 'undefined' && module.exports) module.exports = api; else raiz.Carta = api;
})(typeof window !== 'undefined' ? window : globalThis);
