import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { performance } from 'node:perf_hooks';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const paths = process.argv.slice(2);
assert.equal(paths.length, 2, 'Pass the baseline and candidate Kotlin/Wasm module paths.');
const modules = await Promise.all(paths.map(path => import(pathToFileURL(resolve(path)).href)));
const air = '[Begin Action 0]\n0,0,0,0,-1';
const idle = '[Statedef 0]\ntype=S\nmovetype=I\nphysics=N\nanim=0\nctrl=0';
const frames = 100;
const trials = 5;

function measure(api, count, tinted) {
    const controllers = [idle];
    const effects = tinted ? [['PalFX', 19], ['AllPalFX', 31]] : [];
    for (const [type, period] of effects) {
        controllers.push(`[State 0, tint]
type=${type}
trigger1=Time=0
time=-1
add=24,-8,0
sinadd=12,8,4,${period}`);
    }
    for (let i = 0; i < count; i++) {
        controllers.push(`[State 0, shot ${i}]
type=Projectile
trigger1=Time=0
projanim=0
offset=${i % 24},-40
velocity=0.125,0
ownpal=${i % 4 === 0 ? 1 : 0}
projremovetime=-1`);
    }
    const fight = api.ktCoreCreateFromArchives('Caster', 'Target', air, air, controllers.join('\n'), idle, '', '', '', '');
    try {
        const advance = () => api.ktCoreAdvance(fight, 0, '', 0, '');
        const render = () => api.ktCoreRenderPlan(fight, 0);
        for (let tick = 0; tick < 30; tick++) {
            advance();
            render();
        }
        const probes = JSON.parse(render()).draws.filter(draw => draw.kind === 'projectile');
        assert.equal(probes.length, count);
        if (tinted) {
            assert.equal(probes.filter(draw => draw.palFX.length === 1).length, count / 4);
            assert.equal(probes.filter(draw => draw.palFX.length === 2).length, count * 3 / 4);
        } else {
            assert.ok(probes.every(draw => draw.palFX.length === 0));
        }

        const digest = createHash('sha256');
        let elapsed = 0;
        for (let tick = 0; tick < frames; tick++) {
            advance();
            const start = performance.now();
            const plan = render();
            elapsed += performance.now() - start;
            digest.update(plan);
        }
        assert.equal(api.ktCoreIssues(fight), '');
        return {ms: elapsed / frames, digest: digest.digest('hex'), checksum: api.ktCoreChecksum(fight)};
    } finally {
        api.ktCoreRelease(fight);
    }
}

function compare(count, tinted) {
    const samples = [[], []];
    for (let trial = 0; trial < trials; trial++) {
        const first = trial % 2;
        const results = [];
        for (const index of [first, 1 - first]) {
            results[index] = measure(modules[index], count, tinted);
            samples[index].push(results[index].ms);
        }
        assert.equal(results[0].digest, results[1].digest, 'Render plans differ');
        assert.equal(results[0].checksum, results[1].checksum, 'Fight states differ');
    }
    const [before, after] = samples.map(times => times.sort((a, b) => a - b)[Math.floor(trials / 2)]);
    console.log(`${count} projectiles, ${tinted ? 'animated palettes' : 'no palette effects'}, ${trials} × ${frames} frames. Median ${before.toFixed(3)} → ${after.toFixed(3)} ms/plan. All plan bytes and final checksums matched.`);
}

for (const count of [16, 256]) {
    compare(count, false);
    compare(count, true);
}
