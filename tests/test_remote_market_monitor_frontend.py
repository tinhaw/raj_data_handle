from __future__ import annotations

from pathlib import Path

PAGE = (
    Path(__file__).resolve().parents[1]
    / "apps/web/src/views/WithdrawPendingMonitorView.vue"
)


def test_runtime_parameters_can_be_collapsed_without_unmounting_the_form() -> None:
    source = PAGE.read_text(encoding="utf-8")

    assert "const runtimeParametersExpanded = ref(true)" in source
    assert ":aria-expanded=\"runtimeParametersExpanded\"" in source
    assert "{{ runtimeParametersExpanded ? '收起参数' : '展开参数' }}" in source
    assert '<el-collapse-transition>' in source
    assert 'v-show="runtimeParametersExpanded"' in source
    assert 'id="monitor-runtime-parameters"' in source
