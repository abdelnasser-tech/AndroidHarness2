package com.androidharness.app.router

/**
 * Node child-process compatibility for app-private Termux prefixes.
 *
 * On Android 10+ (W^X), a Node process cannot execve() files in app-private
 * storage, and the bash shim functions that route toolchain binaries through
 * linker64 are not exported to Node children. So a plain spawn('npm') from
 * an MCP server (or 9Router's lazy installs) dies with EACCES. This preload
 * patches child_process so npm/npx/node/sh and other prefix binaries are
 * launched through linker64 (or directly on older Android), with the preload
 * re-applied to Node children so grandchildren get the same treatment.
 * It never changes the shared toolchain or its launchers.
 */
internal object NineRouterNodeRuntime {
    fun preload(useLinker: Boolean): String = """
        const cp = require('node:child_process');
        const fs = require('node:fs');
        const path = require('node:path');
        const prefix = process.env.PREFIX;
        if (prefix && fs.existsSync(prefix + '/bin/node') && !globalThis.__harnessNodeChildPatch) {
          globalThis.__harnessNodeChildPatch = true;
          const node = prefix + '/bin/node';
          const bash = prefix + '/bin/bash';
          const shims = prefix + '/etc/harness-shims.sh';
          let linker = ${if (useLinker) "(process.arch === 'arm64' || process.arch === 'x64' ? '/system/bin/linker64' : '/system/bin/linker')" else "null"};
          if (linker && !fs.existsSync(linker)) linker = null;
          const orig = {
            spawn: cp.spawn, spawnSync: cp.spawnSync,
            execFile: cp.execFile, execFileSync: cp.execFileSync,
            exec: cp.exec, execSync: cp.execSync, fork: cp.fork,
          };
          // Started through linker64, process.execPath names the linker.
          try {
            if (/(^|\/)linker(64)?${'$'}/.test(process.execPath)) process.execPath = node;
          } catch (e) {}
          function via(bin, args) { return linker ? [linker, [bin, ...args]] : [bin, args]; }
          function nodeArgs(args) {
            const argv = Array.isArray(args) ? args.slice() : [];
            if (!argv.includes(__filename)) argv.unshift('--require', __filename);
            return argv;
          }
          function shellQuote(value) {
            return "'" + String(value).replace(/'/g, "'\\''") + "'";
          }
          function withShimsEnv(options) {
            if (!fs.existsSync(shims)) return options;
            const next = Object.assign({}, options || {});
            next.env = Object.assign({}, next.env || process.env);
            if (!next.env.BASH_ENV) next.env.BASH_ENV = shims;
            if (!next.env.PREFIX) next.env.PREFIX = prefix;
            return next;
          }
          function splitArgs(rest) {
            let argv = [], options = {}, callback = null;
            for (const item of rest) {
              if (Array.isArray(item)) argv = item;
              else if (typeof item === 'function') callback = item;
              else if (item && typeof item === 'object') options = item;
            }
            return [argv, options, callback];
          }
          function rewrite(command, argv, options) {
            if (typeof command !== 'string' || !command) return null;
            const base = path.basename(command);
            const bareOrPrefix = command === base || command === prefix + '/bin/' + base;
            if ((base === 'npm' || base === 'npx') && bareOrPrefix) {
              // The shared npm script's shebang points to the shell-UID
              // deployment. Read its CLI with this process's Node instead
              // of executing that shebang.
              const cli = prefix + '/lib/node_modules/npm/bin/' +
                (base === 'npm' ? 'npm-cli.js' : 'npx-cli.js');
              if (fs.existsSync(cli)) {
                return [...via(node, nodeArgs([cli, ...argv])), options];
              }
              return null;
            }
            if ((base === 'node' || base === 'nodejs') && bareOrPrefix) {
              return [...via(node, nodeArgs(argv)), options];
            }
            if ((base === 'sh' || base === 'bash') &&
                (bareOrPrefix || command === '/system/bin/sh' || command === '/bin/sh' ||
                 command === '/bin/bash' || command === '/usr/bin/bash')) {
              if (!fs.existsSync(bash)) return null;
              const args = argv.slice();
              // Lifecycle commands need the app-UID shell shims; bash 5.3
              // no longer sources BASH_ENV for -c, so source them inline.
              if (args[0] === '-c' && typeof args[1] === 'string' && fs.existsSync(shims)) {
                args[1] = '. ' + shellQuote(shims) + ' 2>/dev/null; ' + args[1];
                return [...via(bash, args), options];
              }
              return [...via(bash, args), withShimsEnv(options)];
            }
            // Any other prefix binary: bare names only when PATH resolves
            // them into the prefix, explicit paths only inside prefix/bin.
            let target = null;
            if (command.includes('/')) {
              if (command.startsWith(prefix + '/bin/') && fs.existsSync(command)) target = command;
            } else {
              const pathEnv = (options && options.env && options.env.PATH) || process.env.PATH || '';
              for (const dir of pathEnv.split(':')) {
                if (!dir) continue;
                const clean = dir.replace(/\/+${'$'}/, '');
                if (fs.existsSync(clean + '/' + command)) {
                  if (clean === prefix + '/bin') target = clean + '/' + command;
                  break;
                }
              }
            }
            if (!target) return null;
            let head = '';
            try {
              const fd = fs.openSync(target, 'r');
              const buffer = Buffer.alloc(256);
              const read = fs.readSync(fd, buffer, 0, 256, 0);
              fs.closeSync(fd);
              head = buffer.toString('utf8', 0, read);
            } catch (e) {}
            if (head.charCodeAt(0) === 0x7f && head.slice(1, 4) === 'ELF') {
              // Keep the bin entry path so multi-call binaries see their name.
              return [...via(target, argv), options];
            }
            if (head.startsWith('#!')) {
              const line = head.split('\n')[0];
              if (line.includes('node')) return [...via(node, nodeArgs([target, ...argv])), options];
              const python = prefix + '/bin/python3';
              if (line.includes('python') && fs.existsSync(python)) {
                return [...via(python, [target, ...argv]), options];
              }
            }
            if (fs.existsSync(bash)) return [...via(bash, [target, ...argv]), withShimsEnv(options)];
            return null;
          }
          function applyRewrite(command, argv, options) {
            if (options && options.shell) {
              if (options.shell !== true &&
                  !/(^|\/)(sh|bash)${'$'}/.test(String(options.shell))) return null;
              if (!fs.existsSync(bash)) return null;
              const script = (fs.existsSync(shims)
                ? '. ' + shellQuote(shims) + ' 2>/dev/null; ' : '') +
                [command, ...argv].join(' ');
              const next = Object.assign({}, options, { shell: false });
              return [...via(bash, ['-c', script]), next];
            }
            return rewrite(command, argv, options);
          }
          cp.spawn = function(command, ...rest) {
            const [argv, options] = splitArgs(rest);
            const rewritten = applyRewrite(command, argv, options);
            return rewritten
              ? orig.spawn.call(this, rewritten[0], rewritten[1], rewritten[2])
              : orig.spawn.apply(this, arguments);
          };
          cp.spawnSync = function(command, ...rest) {
            const [argv, options] = splitArgs(rest);
            const rewritten = applyRewrite(command, argv, options);
            return rewritten
              ? orig.spawnSync.call(this, rewritten[0], rewritten[1], rewritten[2])
              : orig.spawnSync.apply(this, arguments);
          };
          cp.execFile = function(command, ...rest) {
            const [argv, options, callback] = splitArgs(rest);
            const rewritten = applyRewrite(command, argv, options);
            if (!rewritten) return orig.execFile.apply(this, arguments);
            return callback
              ? orig.execFile.call(this, rewritten[0], rewritten[1], rewritten[2], callback)
              : orig.execFile.call(this, rewritten[0], rewritten[1], rewritten[2]);
          };
          cp.execFileSync = function(command, ...rest) {
            const [argv, options] = splitArgs(rest);
            const rewritten = applyRewrite(command, argv, options);
            return rewritten
              ? orig.execFileSync.call(this, rewritten[0], rewritten[1], rewritten[2])
              : orig.execFileSync.apply(this, arguments);
          };
          function execRewrite(command, options) {
            if (!fs.existsSync(bash)) return null;
            if (options && options.shell &&
                !/(^|\/)(sh|bash)${'$'}/.test(String(options.shell))) return null;
            const script = (fs.existsSync(shims)
              ? '. ' + shellQuote(shims) + ' 2>/dev/null; ' : '') + command;
            const next = Object.assign({}, options || {});
            delete next.shell;
            return [...via(bash, ['-c', script]), next];
          }
          cp.exec = function(command, ...rest) {
            const [, options, callback] = splitArgs(rest);
            const rewritten = execRewrite(command, options);
            if (!rewritten) return orig.exec.apply(this, arguments);
            return callback
              ? orig.execFile.call(this, rewritten[0], rewritten[1], rewritten[2], callback)
              : orig.execFile.call(this, rewritten[0], rewritten[1], rewritten[2]);
          };
          cp.execSync = function(command, ...rest) {
            const [, options] = splitArgs(rest);
            const rewritten = execRewrite(command, options);
            return rewritten
              ? orig.execFileSync.call(this, rewritten[0], rewritten[1], rewritten[2])
              : orig.execSync.apply(this, arguments);
          };
          cp.fork = function(modulePath, ...rest) {
            const [argv, options] = splitArgs(rest);
            const next = Object.assign({}, options);
            const execPath = next.execPath;
            if (!execPath || execPath === process.execPath || execPath === node ||
                execPath === prefix + '/bin/nodejs' ||
                /(^|\/)linker(64)?${'$'}/.test(execPath)) {
              const source = Array.isArray(next.execArgv)
                ? next.execArgv : (process.execArgv || []);
              const cleaned = [];
              for (let i = 0; i < source.length; i++) {
                if (source[i] === '--require' && source[i + 1] === __filename) { i++; continue; }
                cleaned.push(source[i]);
              }
              next.execPath = linker || node;
              next.execArgv = [...(linker ? [node] : []), ...nodeArgs(cleaned)];
            }
            return orig.fork.call(this, modulePath, argv, next);
          };
          require('node:module').syncBuiltinESMExports();
        }
    """.trimIndent() + "\n"
}
