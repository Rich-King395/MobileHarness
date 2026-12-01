"""Verify and package two public APKs without copying private reports or credentials."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shutil
import xml.etree.ElementTree as ET
import zipfile

import verify_release_channels as baseline
from ci.check_public_scope import MODEL_ADDRESS

ROOT=Path(__file__).resolve().parents[1]
CERT='f06391df26dc56a209ffa93a77280c2237c0eb7c3caa27d923771da197e385c6'
ANDROID='{http://schemas.android.com/apk/res/android}'
IDENTITIES={'release':'org.mobileharness.app.release','deployment':'org.mobileharness.app.deployment.public'}


def inspect_manifest(text,edition):
    d=ET.fromstring(text);app=d.find('application');expected=IDENTITIES[edition]
    baseline.require(d.get('package')==expected,'PUBLIC_PACKAGE_MISMATCH')
    baseline.require(app is not None and app.get(ANDROID+'debuggable','false')=='false','PUBLIC_DEBUGGABLE')
    baseline.require(app.get(ANDROID+'allowBackup')=='false' and app.get(ANDROID+'usesCleartextTraffic')=='false','PUBLIC_DATA_POLICY_CHANGED')
    baseline.require(d.find('instrumentation') is None,'PUBLIC_INSTRUMENTATION')
    components={e.get(ANDROID+'name'):e for e in app if e.tag in ('activity','service','receiver','provider')}
    baseline.require('org.mobileharness.app.MainActivity' in components and baseline.SERVICE_CLASS in components and baseline.CONTROL_CLASS in components,'PUBLIC_COMPONENT_MISSING')
    baseline.require(components[baseline.SERVICE_CLASS].get(ANDROID+'permission')=='android.permission.BIND_ACCESSIBILITY_SERVICE','PUBLIC_SERVICE_PERMISSION')
    baseline.require(components[baseline.CONTROL_CLASS].get(ANDROID+'exported')=='false','PUBLIC_CONTROL_EXPORTED')
    for name,e in components.items():
        baseline.require(not name.startswith(('org.mobileharness.app.Debug','org.mobileharness.app.verification.','org.mobileharness.fixture.')),'PUBLIC_DIAGNOSTIC_COMPONENT')
        if e.tag=='provider':
            baseline.require(e.get(ANDROID+'exported')=='false' and all(a.startswith(expected+'.') for a in e.get(ANDROID+'authorities','').split(';')),'PUBLIC_PROVIDER_POLICY')
    panel='org.mobileharness.app.measurement.DeploymentMeasurementActivity'
    baseline.require((panel in components)==(edition=='deployment'),'PUBLIC_MEASUREMENT_COMPONENT_MISMATCH')
    if edition=='deployment':baseline.require(components[panel].get(ANDROID+'exported')=='false','PUBLIC_MEASUREMENT_EXPORTED')
    sdk=d.find('uses-sdk')
    baseline.require(sdk is not None and sdk.get(ANDROID+'minSdkVersion')=='30','PUBLIC_MIN_SDK_CHANGED')
    return {'application_id':expected,'version_name':d.get(ANDROID+'versionName'),'version_code':int(d.get(ANDROID+'versionCode')),'minimum_android_api':30,'debuggable':False}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sdk',type=Path,required=True);parser.add_argument('--java-home',type=Path,required=True)
    parser.add_argument('--commit',required=True);parser.add_argument('--tag',required=True)
    args=parser.parse_args()
    baseline.require(bool(re.fullmatch('[0-9a-f]{40}',args.commit)),'INVALID_COMMIT')
    baseline.require(bool(re.fullmatch(r'v\d+\.\d+\.\d+-beta\.\d+',args.tag)),'INVALID_TAG')
    version=args.tag[1:];tools=baseline.sdk_tools(args.sdk);assets,_=baseline.verify_prompt_sources(ROOT)
    directory=ROOT/'android-app/app/build/public-release'/args.tag
    baseline.require(not directory.exists(),'PUBLIC_OUTPUT_EXISTS')
    channels={};inputs={}
    for edition,variant in [('release','release'),('deployment','deploymentPublic')]:
        apk=ROOT/f'android-app/app/build/outputs/apk/{variant}/app-{variant}.apk'
        info=inspect_manifest(baseline.run_sdk(tools['apkanalyzer'],['manifest','print',apk],args.java_home),edition)
        expected_version=version if edition=='release' else version+'-deployment'
        baseline.require(info['version_name']==expected_version,'PUBLIC_VERSION_MISMATCH')
        info['signing_certificate_sha256']=baseline.inspect_signer(baseline.run_sdk(tools['apksigner'],['verify','--verbose','--print-certs',apk],args.java_home),CERT)
        baseline.inspect_archive(apk,'release',assets)
        with zipfile.ZipFile(apk) as z:
            libs=[n for n in z.namelist() if n.startswith('lib/') and n.endswith('.so')]
            baseline.require(bool(libs) and all(n.startswith('lib/arm64-v8a/') for n in libs),'PUBLIC_ABI_MISMATCH')
            baseline.require('lib/arm64-v8a/libmobileharness_png.so' in libs,'PUBLIC_PNG_LIBRARY_MISSING')
            for n in z.namelist():
                if n.endswith(('.dex','.json','.txt','.xml')):
                    data=z.read(n)
                    baseline.require(not MODEL_ADDRESS.search(data),'MODEL_ADDRESS_IN_PUBLIC_APK')
        info['apk_filename']=f'MobileHarness-{version}-{edition}.apk'
        data=apk.read_bytes();info['apk_bytes']=len(data);info['apk_sha256']=hashlib.sha256(data).hexdigest();info['abi']=['arm64-v8a']
        channels[edition]=info;inputs[edition]=apk
    baseline.require(channels['release']['version_code']==channels['deployment']['version_code'],'PUBLIC_CODES_DIFFER')
    metadata={'schema_version':'2.0.0','source_tag':args.tag,'source_commit':args.commit,'channels':channels,'validation':{'static_signature_manifest_assets_and_known_secret_patterns':'PASS','new_signed_apks_runtime_tested':False,'local_experiment_results_included':False,'public_configuration_sanitized':True}}
    directory.mkdir(parents=True)
    for edition,apk in inputs.items():shutil.copyfile(apk,directory/channels[edition]['apk_filename'])
    (directory/'RELEASE-METADATA.json').write_text(json.dumps(metadata,indent=2)+'\n',encoding='utf-8',newline='\n')
    names=[x['apk_filename'] for x in channels.values()]+['RELEASE-METADATA.json']
    (directory/'SHA256SUMS.txt').write_text(''.join(hashlib.sha256((directory/n).read_bytes()).hexdigest()+'  '+n+'\n' for n in names),encoding='ascii',newline='\n')
    print(json.dumps({'status':'PASS','source_commit':args.commit,'assets':names+['SHA256SUMS.txt'],'channels':channels}))


if __name__=='__main__':
    try:main()
    except baseline.VerificationError as error:print(json.dumps({'status':'FAIL','reason':str(error)}));raise SystemExit(1)
