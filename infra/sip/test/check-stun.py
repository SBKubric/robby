"""Check both Compose profiles and render the proxy config without starting a container."""

import configparser
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
DOMAIN = 'sip.example.com'


class StunTest(unittest.TestCase):
    def render(self, enabled=None):
        env = dict(PATH=os.environ['PATH'], SIP_DOMAIN=DOMAIN, COMPOSE_PROFILES='')
        if enabled is not None:
            env['STUN_ENABLED'] = enabled
        config = subprocess.check_output(
            ['docker', 'compose', '--env-file', os.devnull, 'config', '--format', 'json'], cwd=ROOT, env=env,
        )
        services = json.loads(config)['services']
        self.assertNotIn('certbot', services)
        proxy = services['flexisip']['environment']
        # Exercise the entrypoint through rendering only. Never touch /run or read a real account file.
        script = (ROOT / 'flexisip/entrypoint.sh').read_text()
        prefix, marker, _ = script.partition('if [ "$SERVER" = b2bua ]; then')
        self.assertTrue(marker)
        self.assertIn('RUN=/run/flexisip\n', prefix)
        prefix = prefix.replace('RUN=/run/flexisip\n', 'RUN="$PWD"\n').replace(
            'render /etc/flexisip/flexisip.conf.template', 'render "$TEMPLATE"',
        )
        with tempfile.TemporaryDirectory() as work:
            subprocess.run(
                ['sh', '-s'], input=prefix + '\nexit 0\n', text=True, cwd=work, check=True, capture_output=True,
                env=dict(proxy, PATH=env['PATH'], TEMPLATE=str(ROOT / 'flexisip/flexisip.conf.template')),
            )
            conf = configparser.ConfigParser(interpolation=None, strict=False)
            conf.read(Path(work) / 'flexisip.conf')
            self.assertEqual('3478', conf['stun-server']['port'])
            self.assertTrue(conf['module::MediaRelay'].getboolean('enabled'))
            return conf['stun-server'].getboolean('enabled')

    def test_existing_edge_stun(self):
        self.assertFalse(self.render('false'))

    def test_standalone_default(self):
        self.assertTrue(self.render())

    def test_invalid_setting_is_rejected(self):
        with self.assertRaises(subprocess.CalledProcessError) as failure:
            self.render('off')
        self.assertIn('STUN_ENABLED', failure.exception.stdout)


if __name__ == '__main__':
    unittest.main()
