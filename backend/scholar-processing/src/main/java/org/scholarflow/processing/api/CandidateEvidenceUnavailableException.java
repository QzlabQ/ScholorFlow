package org.scholarflow.processing.api;

/** 历史候选没有可复核的证据快照时，拒绝把当前资料冒充为原件。 */
public final class CandidateEvidenceUnavailableException extends RuntimeException {}
