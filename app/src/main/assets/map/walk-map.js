const map = L.map('map', { maxZoom: 19, attributionControl: false });
const tiles = L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
  attribution: '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors',
});
L.control.attribution({ prefix: false }).addTo(map);
const outline = L.polyline([], { color: '#ffffff', weight: 8, interactive: false });
const line = L.polyline([], { color: '#176752', weight: 4, interactive: false });
const start = L.circleMarker([0, 0], { radius: 5, color: '#ffffff', weight: 2, fillColor: '#176752', fillOpacity: 1 });
const finish = L.circleMarker([0, 0], { radius: 5, color: '#ffffff', weight: 2, fillColor: '#173e62', fillOpacity: 1 });
let initialized = false;

const FitControl = L.Control.extend({
  options: { position: 'topright' },
  onAdd() {
    const button = L.DomUtil.create('button', 'fit-walk');
    button.type = 'button';
    button.textContent = 'Fit walk';
    L.DomEvent.disableClickPropagation(button);
    L.DomEvent.on(button, 'click', fitWalk);
    return button;
  },
});

function fitWalk() {
  map.fitBounds(line.getBounds(), { padding: [30, 30], maxZoom: 17 });
}

function showWalk(segments, fit) {
  if (!segments.length) return;
  if (!initialized) {
    initialized = true;
    tiles.addTo(map);
    outline.addTo(map);
    line.addTo(map);
    start.addTo(map);
    finish.addTo(map);
    new FitControl().addTo(map);
  }
  outline.setLatLngs(segments);
  line.setLatLngs(segments);
  start.setLatLng(segments[0][0]);
  const last = segments[segments.length - 1];
  finish.setLatLng(last[last.length - 1]);
  if (fit) fitWalk();
}
