import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { sff } from '../../src/formats.js';
import { paletteRgba } from '../../src/kotlin/sprite-palette.js';

const [game, modulePath, caseName, expectedPath] = process.argv.slice(2);
assert.ok(expectedPath, 'Pass the prepared game directory, Wasm module, probe case, and native trace.');
const reference = JSON.parse(readFileSync(expectedPath, 'utf8'));
const pause = Object.hasOwn(reference.projectilePauses, caseName);
const multiHit = Object.hasOwn(reference.projectileMultiHit ?? {}, caseName);
const sameAction = caseName === 'projectile-same-action';
const heldEnd = caseName === 'projectile-held-removal';
const timed = heldEnd || caseName === 'projectile-timed-motion';
const heldClash = caseName === 'projectile-held-clash';
const lifecycle = heldClash || caseName === 'projectile-lifecycle';
const origins = caseName === 'projectile-origin' || caseName === 'projectile-origin-shifted';
const trackProjectiles = lifecycle || origins || pause || timed || sameAction || multiHit;
assert.ok(trackProjectiles || Object.hasOwn(reference.probes, caseName), `Unknown probe case: ${caseName}`);
const expected = reference.probes[caseName];
const api = await import(pathToFileURL(resolve(modulePath)).href);
const shared = readFileSync(`${game}/data/common1.cns`, 'latin1');
const file = (side, name) => readFileSync(`${game}/chars/ktpal${side}/${name}`);
const text = (side, name) => file(side, name).toString('latin1');
const both = name => [text(1, name), text(2, name)];
const cns = side => [shared, text(side, 'base.cns').split(/^\[statedef\s/im)[0], text(side, 'probe.st')].join('\n');
const guarded = caseName === 'guard' || ((pause || multiHit) && caseName.includes('-guard'));
const projectile = caseName.endsWith('projectile');
const timedMarkers = ['linear', 'linear-end', 'accelerated', 'accelerated-end', 'instant', 'instant-end', 'plain'];
const markers = sameAction ? ['timed-1', 'timed-2', 'timed-3', 'zero-1', 'zero-2', 'zero-3', 'held', 'zero-held',
    'to-hold-1', 'to-hold-2', 'in-hold-1', 'in-hold-2']
    : multiHit ? ['flight-1', 'flight-2', 'flight-3', 'removal-1', 'removal-2']
    : heldEnd ? [...timedMarkers, 'accelerated-hold', 'instant-hold']
    : timed ? timedMarkers
    : pause ? ['flight-1', 'flight-2', 'removal-1', 'removal-2', 'removal-3']
    : origins ? ['p1-right', 'p2-right', 'left', 'right', 'p1-left', 'p2-left', 'front', 'back']
    : ['timed', 'expired', 'shot', 'hit', 'clash-left', 'cancelled-left', 'clash-right', 'cancelled-right'];
const windup = ([left]) => left.join(',') === '20,190,70';
const center = caseName === 'projectile-origin-shifted' ? 80 : 0;
const handle = api.ktCoreCreateFromArchives('Palette Probe 1', 'Palette Probe 2',
    ...both('probe.air'), cns(1), cns(2), ...both('probe.cmd'), text(1, 'ktpal1.def'), text(2, 'ktpal2.def'));
try {
    api.ktCoreSetup(handle, (center - 32) * 256, 0, (center + 32) * 256, 0);
    // The shifted 1.1b1 fixture places the camera 40 canonical pixels left of the fighter midpoint.
    const cameraCenter = center / 2;
    api.ktCoreConfigureArena(handle, cameraCenter - 160, cameraCenter + 160, 0, false, true);
    const banks = [sff(file(1, 'probe.sff')), sff(file(2, 'probe.sff'))];
    const frames = [], contacts = [], projectileFrames = [], clashes = [];
    for (let tick = 0; tick < 78; tick++) {
        api.ktCoreAdvance(handle, 0, '', guarded ? 8 : 0, '');
        const plan = JSON.parse(api.ktCoreRenderPlan(handle, 0));
        frames.push(banks.map((bank, side) => {
            const draw = plan.draws.find(sprite => sprite.kind === 'fighter' && sprite.side === side);
            const sprite = bank.sprites.findIndex(entry => entry.group === draw.group && entry.number === draw.number);
            const pixel = bank.decode(sprite).rgba.subarray(0, 4);
            return [...paletteRgba(pixel, draw.palFX).subarray(0, 3)];
        }));
        if (trackProjectiles) {
            const active = lifecycle ? JSON.parse(api.ktCoreProjectiles(handle)) : [];
            const positions = {};
            for (const draw of plan.draws.filter(draw => draw.kind === 'projectile')) {
                assert.ok(markers[draw.number - 4], `Unrecognized projectile sprite ${draw.number}`);
                if (lifecycle && draw.number % 2 === 1) {
                    const id = 210 + Math.floor((draw.number - 4) / 2) * 10;
                    assert.ok(!active.some(shot => shot.id === id), 'Removal sprite was listed as active');
                }
                const worldX = (draw.axisX - 480) / (1.4 * plan.cameraZoom) + plan.cameraX;
                positions[markers[draw.number - 4]] = Math.round((worldX - center) * 256) / 256;
            }
            projectileFrames.push(positions);
            clashes.push(...JSON.parse(api.ktCoreProjectileClashes(handle)));
        }
        for (const contact of JSON.parse(api.ktCoreContacts(handle))) contacts.push({tick, ...contact});
    }
    assert.equal(api.ktCoreIssues(handle), '');
    const firstWindup = frames.findIndex(windup);
    if (trackProjectiles) {
        assert.ok(firstWindup > 0, 'Projectile windup was not rendered.');
        const expectedFrames = multiHit ? reference.projectileMultiHit[caseName].frames
            : sameAction ? reference.projectileSameAction
            : heldEnd ? reference.projectileHeldRemoval
            : timed ? reference.projectileTimedMotion
            : pause ? reference.projectilePauses[caseName].frames
            : origins ? reference.projectileOrigins[caseName]
            : heldClash ? reference.projectileHeldClash : reference.projectileLifecycle;
        const actual = projectileFrames.slice(firstWindup - 1, firstWindup - 1 + expectedFrames.length);
        assert.equal(actual.length, expectedFrames.length);
        for (const [frame, native] of expectedFrames.entries()) {
            assert.deepEqual(Object.keys(actual[frame]).sort(), Object.keys(native).sort(), `Projectile sprites on frame ${frame - 1}`);
            for (const [sprite, x] of Object.entries(native)) {
                // Native positions come from colored raster extents, including flipped sprite edges.
                assert.ok(Math.abs(actual[frame][sprite] - x) <= (origins ? 1 : 0.5),
                    `${sprite} at frame ${frame - 1}: expected x = ${x}, got ${actual[frame][sprite]}`);
            }
        }
    }
    if (multiHit) {
        const native = reference.projectileMultiHit[caseName];
        for (const [frame, rgb] of native.defender.entries()) {
            assert.deepEqual(frames[firstWindup - 1 + frame][1], rgb, `${caseName} defender RGB on frame ${frame - 1}`);
        }
        assert.equal(contacts.length, caseName === 'projectile-multihit-keep' ? 2 : 3, `${caseName} contact count`);
        for (const {attacker, defender, guarded: wasGuarded, damage} of contacts) {
            assert.deepEqual([attacker, defender, wasGuarded, damage], [3, 2, guarded, guarded ? 2 : 10]);
        }
        assert.deepEqual(clashes, []);
        assert.equal(api.ktCoreProjectiles(handle), '[]');
        console.log(`${caseName}: ${contacts.length} hits, defender colors and projectile poses matched the native executable.`);
    } else if (origins || timed || sameAction) {
        assert.deepEqual(contacts, []);
        assert.deepEqual(clashes, []);
        assert.equal(api.ktCoreProjectiles(handle), '[]');
        console.log(`${caseName}: projectile positions matched the native executable.`);
    } else {
        assert.equal(contacts.length, 1);
        const {tick: impact, attacker, defender, guarded: wasGuarded, damage} = contacts[0];
        if (pause) {
            assert.deepEqual([attacker, defender, wasGuarded, damage], [3, 2, guarded, guarded ? 2 : 10]);
            const reaction = frames.findIndex(([, right]) => right.join(',') === (guarded ? '56,200,104' : '120,100,160'));
            assert.equal(reaction - firstWindup, reference.projectilePauses[caseName].reactionTick);
            assert.equal(reaction, impact + 1);
            assert.deepEqual(clashes, []);
            assert.equal(api.ktCoreProjectiles(handle), '[]');
            console.log(`${caseName}: projectile poses and positions matched the native executable.`);
        } else if (lifecycle) {
            assert.deepEqual([defender, wasGuarded, damage], [2, false, 10]);
            assert.equal(impact, firstWindup);
            assert.equal(clashes.length, 1);
            assert.ok(clashes[0].firstCancelled && clashes[0].secondCancelled);
            assert.equal(api.ktCoreProjectiles(handle), '[]');
            console.log(`${caseName}: hit, expiry and clash removal frames matched the native executable.`);
        } else {
            assert.deepEqual([attacker, defender, wasGuarded, damage], [projectile ? 3 : 1, 2, guarded, guarded ? 2 : 10]);
            if (projectile) {
                assert.ok(firstWindup >= 0, 'Projectile windup was not rendered.');
                assert.equal(impact - firstWindup, reference.launchToContactTicks[caseName], `${caseName} launch to contact ticks`);
            }
            for (const [tick, left, right] of expected) {
                assert.deepEqual(frames[impact + tick], [left, right], `${caseName} tick ${tick}`);
            }
            console.log(`${caseName}: ${expected.length} native RGB samples matched on both fighters.`);
        }
    }
} finally {
    api.ktCoreRelease(handle);
}
