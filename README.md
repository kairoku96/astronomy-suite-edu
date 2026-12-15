# Orrerium

<img src="assets/icon/orrerium.png" alt="Orrerium icon: Saturn, ray-traced from the app's own textures" width="140" align="right">

**An interactive 3-D Solar System for learning astronomy.** Orrerium pairs a physically
accurate, real-time model of the Solar System with guided lessons that run inside it. Each
lesson step sets up the real sky or the real planets, flies the camera there, and draws its
explanation straight into the scene.

![Lesson "How Big Does It Look?": the Moon exactly covering the Sun during the 2024 total eclipse over Niagara Falls, with live angular sizes and the lesson panel](docs/img/lesson-eclipse-angular-size.png)

<sub>*How Big Does It Look?* The real total eclipse of April 8, 2024 over Niagara Falls. The
Sun and Moon both measure about half a degree, and the panel works out why.</sub>

## Highlights

- **Guided lessons** for two university courses: AST101 (*Exploring the Solar System*, 15
  lessons) and AST221 (*Astrophysics I*, 12 lessons). They include check questions with
  hints and an AI tutor that won't give the answers away.
- **A live, accurate Solar System.** The planets move under their mutual gravity from JPL
  Horizons initial conditions, and the Moon follows the full ELP/MPP02 lunar theory. Every
  position a lesson shows is read from that running model, never from a table of answers.
- **A planetarium**, with the real sky from any place on Earth at any date. It is checked
  against astropy to within 0.01°.
- **Eclipses**, with paths of totality on a 3-D globe that agree with NASA's to about 1 km.
- **Real spacecraft**: Apollo 8 to Artemis II, Voyager, Cassini, New Horizons and Juno,
  replayed in 3-D on their real trajectories.
- **Cinematic rendering**: scripted camera shots with physically based light and exposure,
  played live or rendered to video.

## Lessons

Open **Education → Lessons…**, pick a course, then pick a lesson. A lesson panel docks
beside the 3-D view. As you step through, the real Solar System reconfigures itself: it
shows only the bodies that matter, sets the date and clock speed, flies the camera into
place, and draws labels, measurements and formulas into the scene or onto the sky. You
keep full control of the camera, and sliders let you change the experiment. **Esc** puts
the simulation back exactly as you left it.

![The lesson picker, with the AST101 and AST221 courses and per-lesson progress](docs/img/lesson-picker.jpg)

<table>
<tr>
<td width="50%"><img src="docs/img/lesson-pole-altitude.png" alt="Reading the Sky: the north celestial pole above Mississauga, its altitude equal to the observer's latitude"><br>
<b>Reading the Sky.</b> On the real evening sky over Mississauga, the celestial pole stands
at your latitude. Pick another place and watch it move.</td>
<td width="50%"><img src="docs/img/lesson-kepler-equal-areas.jpg" alt="Orbits That Stretch: Mercury's orbit divided into equal-time wedges"><br>
<b>Orbits That Stretch.</b> Kepler's second law, live: the real Mercury sweeps out equal
areas in equal times, fast at perihelion and slow at aphelion.</td>
</tr>
<tr>
<td><img src="docs/img/lesson-mars-retrograde.png" alt="Mars Goes Backwards: the real retrograde loop of Mars in 2026-27 against Cancer and Leo"><br>
<b>Mars Goes Backwards.</b> The real retrograde loop of 2026–27, plotted night by night
against the stars of Cancer and Leo.</td>
<td><img src="docs/img/lesson-flux-bubble.png" alt="Luminosity & Flux: the Sun inside a Gaussian bubble, with packets of light crossing it"><br>
<b>Luminosity &amp; Flux.</b> Wrap the Sun in a bubble of any size or shape and count
the light crossing it. The total is always the same: the Sun's luminosity.</td>
</tr>
<tr>
<td><img src="docs/img/lesson-kirkwood-gaps.jpg" alt="Gaps in the Asteroid Belt: a histogram of 877,256 real asteroids with the Kirkwood gaps at Jupiter resonances"><br>
<b>Gaps in the Asteroid Belt.</b> 877,256 real asteroids, binned by orbit size. The
Kirkwood gaps fall exactly at the orbital resonances with Jupiter.</td>
<td><img src="docs/img/lesson-check-hint.png" alt="A check question answered wrongly, with feedback that explains the mistake without revealing the answer"><br>
<b>Check yourself.</b> A wrong answer says what that choice gets wrong, without giving
the right one away. <i>Stuck?</i> asks the AI tutor for a hint.</td>
</tr>
</table>

<p align="center"><img src="docs/img/lesson-telescope-diffraction.png" width="640" alt="Telescope Power: Pluto and Charon through a 1 m telescope, merged into one blob by the air from the ground, resolved into two diffraction patterns from space"></p>

<p align="center"><sub><b>Telescope Power.</b> Pluto and Charon through a 1 m telescope.
From the ground, the air smears them into one blob. From space, the telescope reaches its
diffraction limit: two stars, each with its rings.</sub></p>

### AST101: Exploring the Solar System

| # | Lesson | What you explore |
|---|--------|------------------|
| 1 | How Big Does It Look? | Angular size: why the Moon can cover the Sun, measuring the sky with your hand, and Jupiter's tiny disc |
| 2 | How Far Is Light? | The scale of the Solar System and light travel time, from the Sun to every planet |
| 3 | Reading the Sky | Altitude, azimuth and the celestial pole on the real sky over the UTM campus |
| 4 | Moon Phases and Eclipses | Phases, earthshine, why one face always points at us, and why eclipses are rare |
| 5 | Orbits That Stretch | Ellipses, eccentricity, perihelion and aphelion, and Kepler's second law |
| 6 | Mars Goes Backwards | Retrograde motion of the real Mars, and why Venus shows phases |
| 7 | Stellar Parallax | Earth's orbit as a baseline: the shift Tycho looked for and could not see |
| 8 | Weighing the Solar System | Kepler's third law: weigh the Sun from Earth's year and Jupiter from its moons |
| 9 | Luminosity & Flux | The inverse-square law behind each planet's sunlight |
| 10 | Hot Bodies Glow | Blackbodies, colour and temperature, and each planet's temperature |
| 11 | Spectral Lines | Hydrogen's energy levels and the Balmer lines in Vega's spectrum |
| 12 | Telescope Power | Collecting area, diffraction, seeing and adaptive optics |
| 13 | Jupiter's Moons in Step | Io, Europa and Ganymede in their 1 : 2 : 4 resonance |
| 14 | Gaps in the Asteroid Belt | The Kirkwood gaps in the real asteroid belt |
| 15 | The Sun Wobbles Too | Finding exoplanets: the Sun's wobble, radial velocity and transits |

### AST221: Astrophysics I

Twelve lessons follow the first half of the course: Reading the Sky, How Big Does It Look?,
Telescope Power, Orbits That Stretch, Weighing the Solar System, Luminosity, Flux &
Intensity, Hot Bodies Glow, **Project 1: Blackbody Radiation**, How Bright?, Measuring
Distance, The Sun Wobbles Too, and **Titan Lab**. Project 1 is a coding lesson: you fill in
Python cells that run inside the app and draw their results into the scene (this needs
Python 3 with numpy and astropy). Titan Lab rehearses the final project: log Titan's position
night after night through a simulated telescope and fit its orbit.

[`docs/LESSON_PLAN_AST101.md`](docs/LESSON_PLAN_AST101.md) and
[`docs/LESSON_PLAN.md`](docs/LESSON_PLAN.md) map each course's topics to the lessons.
[`docs/TECHNICAL.md`](docs/TECHNICAL.md#lesson-studio-internals) describes every AST221 step
and how the lessons are built.

### The AI tutor

**Help → Ask AI Assistant…** opens a chat that sees what you see: the lesson step, its
narration and readouts, your slider settings, the simulated date and the local sky. Ask
"what does this step mean?" or "what is the bright thing low in the east?". On a check
question it tutors with hints first and only gives the answer if you ask for it outright.
It runs on Google Gemini's free tier and needs a free API key, which you paste in once.

## Explore the Solar System

Outside the lessons, Orrerium is a full Solar System simulator.

![The main window: object tree, time controls and the Solar System tilted to show its orbits](docs/img/app-main-window.jpg)

### Planets up close

Scroll to fly the camera toward any body, down to less than half a radius above its
surface. The camera uses true perspective, and bodies are drawn on the GPU from measured
surface maps, with scattering atmospheres, clouds, city lights and ring shadows.

<table>
<tr>
<td width="50%"><img src="docs/img/earth.jpg" alt="Earth in daylight over Europe and Africa, with city lights along the night side"></td>
<td width="50%"><img src="docs/img/saturn.jpg" alt="Saturn from a few radii out, its rings widening toward the camera"></td>
</tr>
</table>

### Real orbits, real tilts

The planets, dwarf planets, comets and asteroids move under their mutual gravity, integrated
by a symplectic Wisdom–Holman map with general relativity. Tilting the view shows each orbit
at its real inclination.

![The inner Solar System tilted about 32° off top-down, showing the orbits' inclinations](docs/img/orbit-inclinations.jpg)

### Sky from Earth

A planetarium for any place on Earth and any date: about 360,000 real stars (the Yale Bright
Star Catalogue and Tycho-2), the Milky Way from Gaia, constellations, and the Sun, Moon and
planets where they really are, with twilight and atmospheric refraction.

<table>
<tr>
<td width="50%"><img src="docs/img/sky-orion.png" alt="A winter evening over Greenwich: Orion and Taurus with Jupiter, looking south"></td>
<td width="50%"><img src="docs/img/sky-total-eclipse.png" alt="The total solar eclipse of April 8, 2024 seen from Dallas, with the corona"></td>
</tr>
<tr>
<td>A winter evening over Greenwich, looking south.</td>
<td>Totality from Dallas, April 8, 2024.</td>
</tr>
</table>

### Eclipses on the globe

The Earth Explorer globe shows any solar eclipse's path of totality, its limits and the
moving shadow, and gives local circumstances anywhere on Earth. The paths agree with NASA's
tables to about a kilometre.

![The path of totality of the April 8, 2024 eclipse across North America](docs/img/eclipse-path-globe.jpg)

### Spacecraft missions

Missions fly inside the same scene with a timeline of their events. Apollo 8, 13, Artemis I
and II, and Chandrayaan-3 travel to the Moon; Voyager 1 and 2, Cassini, New Horizons and Juno
go to the outer planets. A **transfer planner** solves Lambert's problem between any two
bodies, draws porkchop plots and flies the transfer in 3-D.

<table>
<tr>
<td width="50%"><img src="docs/img/mission-apollo8.jpg" alt="Apollo 8 in lunar orbit, December 1968"></td>
<td width="50%"><img src="docs/img/mission-cassini.jpg" alt="Cassini's orbits around Saturn"></td>
</tr>
<tr>
<td>Apollo 8 in lunar orbit, December 1968.</td>
<td>Cassini's orbits around Saturn.</td>
</tr>
</table>

### Sky events

Find what's coming: conjunctions, oppositions, greatest elongations, transits, occultations,
meteor showers and eclipses. Jump to any event in 3-D, or see it from Earth.

![The Sky events panel listing the coming year's conjunctions, occultations and eclipses](docs/img/sky-events.jpg)

### Cinematics

Scripted camera shots, written as short text files in [`cinematics/`](cinematics), play live
in the app (**Cinema** menu) or render to image frames and video. Light is handled
physically, with auto exposure, eye adaptation and lens effects.

<table>
<tr>
<td width="50%"><img src="docs/img/cinematic-earthrise.jpg" alt="Earthrise over the lunar horizon from lunar orbit"></td>
<td width="50%"><img src="docs/img/cinematic-lunar-eclipse.jpg" alt="The Moon turned red inside Earth's shadow during a total lunar eclipse"></td>
</tr>
<tr>
<td>Earthrise from 110 km above the Moon.</td>
<td>The Moon in Earth's shadow during a total lunar eclipse.</td>
</tr>
</table>

## Accuracy

The model is tested against professional ephemerides and published data (`./gradlew test`):

| What | Checked against | Agreement |
|------|-----------------|-----------|
| Planet positions, 1950–2100 | JPL Horizons | within 0.03″ (Neptune 0.14″ by 2100) |
| The Moon | JPL DE441 | within 0.05″ (full ELP/MPP02 theory) |
| Planetarium positions | astropy (ERFA/SOFA), five sites, 1995–2040 | stars 0.003°, Sun, Moon and planets 0.01° |
| Solar eclipse paths, 2017 and 2024 | NASA path tables | 0.3 km and 1.3 km; totality within 1 s on the central line |

The physics and the tests behind each feature are described in
[`docs/TECHNICAL.md`](docs/TECHNICAL.md).

## Getting started

### Download

Ready-to-run builds for **Windows** (installer or portable zip) and **macOS** (Apple
Silicon and Intel `.dmg`) are produced by the **Packages** workflow. Open its latest run
under [Actions](https://github.com/kairoku96/orrerium/actions/workflows/package.yml) and
download from *Artifacts*. Each build includes its own Java runtime, so nothing else needs
to be installed.

- **Windows:** run `Orrerium-<version>-setup.exe`, a per-user install that needs no
  administrator rights. Or unzip the portable build and run `Orrerium\Orrerium.exe`. The
  builds aren't code-signed yet, so SmartScreen may warn you the first time: choose
  **More info → Run anyway**.
- **macOS:** open the `.dmg` and drag Orrerium to Applications. Because the build isn't
  notarized yet, allow it once: on macOS 15 and later under **System Settings → Privacy &
  Security → Open Anyway**, on earlier versions by Control-clicking the app and choosing
  **Open**.

### Run from source

Requirements:

- **JDK 24** or later.
- **JOGL 2.6 and GlueGen 2.6**, from the [JogAmp archive](https://jogamp.org/deployment/archive/master/).
  By default the build looks for them one folder above the project; set `-PjoglDir=…`
  and `-PgluegenDir=…` to use another location.
- Optional: **Python 3 with numpy and astropy**, only for the Project 1 coding lesson.

```bash
./gradlew run          # build and run
./gradlew run -Pcpu    # draw on the CPU instead of the GPU
./gradlew test         # run the accuracy and unit tests
```

On Windows, `./run.ps1` builds and runs without Gradle. To build installers yourself, see
[Building the packages](docs/TECHNICAL.md#building-the-packages).

### Controls

| Action | Control |
|--------|---------|
| Fly toward or away from the target | Scroll wheel, or `+` / `-` |
| Orbit the view | Drag |
| Tilt, turn, back to top-down | `[` `]`, `,` `.`, `\` |
| Open the lessons | Ctrl+L |
| Go to a date / jump to today | Ctrl+G / Ctrl+T |
| Next sky events | Ctrl+E |
| All controls | F1 |

Settings and lesson progress are saved in `~/.orrerium/`.

## Documentation

- [`docs/TECHNICAL.md`](docs/TECHNICAL.md): every feature in depth, with the physics,
  accuracy tests, developer flags, packaging, data sources and source layout.
- [`docs/LESSON_PLAN_AST101.md`](docs/LESSON_PLAN_AST101.md) and
  [`docs/LESSON_PLAN.md`](docs/LESSON_PLAN.md): how the lessons map to the AST101 and
  AST221 courses.
- [`assets/textures/ATTRIBUTION.md`](assets/textures/ATTRIBUTION.md): credits for the
  surface maps.

## Data and credits

Orrerium is built on public scientific data: JPL Horizons (planets, small bodies and
spacecraft), the ELP/MPP02 lunar theory (IMCCE), the Yale Bright Star and Tycho-2
catalogues, ESA Gaia (via NASA SVS) for the Milky Way, d3-celestial for constellation
lines, and surface maps from NASA (Blue Marble, Black Marble, LRO, MGS), Solar System
Scope and GEBCO. The full list is in
[Data sources](docs/TECHNICAL.md#data-sources).

## License

Released under the MIT License; see [LICENSE](LICENSE).
