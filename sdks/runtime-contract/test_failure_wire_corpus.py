import copy
import json
from pathlib import Path
import sys
sys.path.insert(0, str(Path(__file__).parent))
import pytest
from validate_saturation_wire_corpus import ContractError, validate_document


def corpus():
    return json.loads(Path(__file__).with_name('failure-wire-corpus.json').read_text())


def test_failure_corpus_is_valid():
    validate_document(corpus())


def test_failure_corpus_completes_warm_invocations_over_http_only():
    data = corpus()
    assert data['schemaVersion'] == 'nanofaas.runtime-failures/v2'
    assert data['completion'] == 'http-response'
    assert data['callbackSources'] == ['none', 'env', 'header', 'both']
    assert set(data['contractDefinitions']) == {
        'success', 'handler-error', 'handler-timeout', 'output-too-large',
        'envelope-serialization-failure', 'malformed-invocation-json', 'ingress-io-timeout'}
    assert all(case['callbackRequests'] == 0 for case in data['contractDefinitions'].values())
    malformed = data['contractDefinitions']['malformed-invocation-json']
    assert (malformed['httpStatus'], malformed['errorCode'], malformed['handlerStarted']) == (400, 'INVALID_JSON', False)
    assert data['invocationEnvelope']['malformedExecutionIds'] == ['present', 'absent']
    # Incomplete JSON, then valid JSON that is not an invocation envelope: one answer for all.
    assert data['invocationEnvelope']['malformedBodies'] == [
        '{', '', '[]', 'null', '{"input":null,"metadata":"not-an-object"}']
    assert 'malformedCallbackRuntimes' not in data['invocationEnvelope']


MUTATIONS = {
    'status': lambda d: d['contractDefinitions']['envelope-serialization-failure'].update(httpStatus=200),
    'callback-request': lambda d: d['contractDefinitions']['success'].update(callbackRequests=1),
    'malformed-code': lambda d: d['contractDefinitions']['malformed-invocation-json'].update(errorCode=None),
    'malformed-started': lambda d: d['contractDefinitions']['malformed-invocation-json'].update(handlerStarted=True),
    'completion': lambda d: d.update(completion='callback'),
    'missing-source': lambda d: d['callbackSources'].remove('none'),
    'legacy-runtime-list': lambda d: d['invocationEnvelope'].update(malformedCallbackRuntimes=['java-lite']),
    'missing-absent-id': lambda d: d['invocationEnvelope']['malformedExecutionIds'].remove('absent'),
    'no-wrong-shape': lambda d: d['invocationEnvelope'].update(malformedBodies=['{']),
    'valid-envelope-as-malformed': lambda d: d['invocationEnvelope']['malformedBodies'].append('{"input":1}'),
    'complete-json-first': lambda d: d['invocationEnvelope']['malformedBodies'].reverse(),
    'no-complete-json': lambda d: d['invocationEnvelope'].update(malformedBodies=['{', '']),
    'callback-definition': lambda d: d['contractDefinitions'].update({'callback-io-timeout': {
        'httpStatus': 200, 'errorCode': None, 'handlerStarted': True, 'callbackRequests': 0}}),
    'attempt': lambda d: d['config'].update(dispatchAttempt=0),
    'deadline': lambda d: d['config'].update(deadlineMs=float('inf')),
    'timeout-after-deadline': lambda d: d['config'].update(handlerTimeoutMs=d['config']['deadlineMs']),
    'legacy-path': lambda d: d['config'].update(legacyCallbackPath='/callbacks'),
    'counters': lambda d: d['finalCounters'].update(activeHandlers=1),
    'body': lambda d: d.update(successOutput={'result': 'wrong'}),
    'error': lambda d: d['contractDefinitions']['envelope-serialization-failure'].update(errorCode=None),
    'missing-callback-requests': lambda d: d['contractDefinitions']['handler-error'].pop('callbackRequests'),
    'boolean-status': lambda d: d['contractDefinitions']['envelope-serialization-failure'].update(httpStatus=True),
    'boolean-requests': lambda d: d['contractDefinitions']['success'].update(callbackRequests=False),
    'follow-up': lambda d: d.update(followUpCase='handler-error'),
}


@pytest.mark.parametrize('mutation', sorted(MUTATIONS))
def test_failure_corpus_rejects_contradictions(mutation):
    data = copy.deepcopy(corpus())
    MUTATIONS[mutation](data)
    with pytest.raises(ContractError):
        validate_document(data)
