import json
from pathlib import Path


def test_analytics_rest_contract_examples_are_shared_with_gateway_and_browser():
    root = Path(__file__).resolve().parents[2]
    schema = json.loads((root / 'contracts/analytics.schema.json').read_text(encoding='utf-8'))
    cases = json.loads((root / 'contracts/analytics.cases.json').read_text(encoding='utf-8'))

    assert set(schema['$defs']) == {
        'AnalyticsCell', 'TraceValue', 'TopicMetric', 'DailyMetric', 'FeedbackSummary',
        'FeedbackRecord', 'AnswerOption', 'TraceQuality', 'AnalyticsSummary',
        'FeedbackRequest', 'FeedbackMutationReceipt',
    }
    assert {case['schema'] for case in cases} == set(schema['$defs']) - {
        'AnalyticsCell', 'TraceValue', 'TopicMetric', 'DailyMetric', 'FeedbackSummary',
        'FeedbackRecord', 'AnswerOption', 'TraceQuality',
    }
    assert (root / 'frontend/src/api/generated/analytics.d.ts').is_file()
