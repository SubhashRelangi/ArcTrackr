package com.subhashrelangi.arctrackr.service

import com.subhashrelangi.arctrackr.engine.category.*

/**
 * Backward-compatibility shims mapping legacy service package references
 * to the segregated [com.subhashrelangi.arctrackr.engine.category] domain module.
 */
typealias CategoryInferenceEngine = com.subhashrelangi.arctrackr.engine.category.CategoryInferenceEngine
typealias CategorySource = com.subhashrelangi.arctrackr.engine.category.CategorySource
typealias CategoryInferenceStatus = com.subhashrelangi.arctrackr.engine.category.CategoryInferenceStatus
typealias CategoryInferenceConfidence = com.subhashrelangi.arctrackr.engine.category.CategoryInferenceConfidence
typealias EvidenceType = com.subhashrelangi.arctrackr.engine.category.EvidenceType
typealias CategoryInferenceEvidence = com.subhashrelangi.arctrackr.engine.category.CategoryInferenceEvidence
typealias CategoryInferenceInput = com.subhashrelangi.arctrackr.engine.category.CategoryInferenceInput
typealias CategoryInferenceResult = com.subhashrelangi.arctrackr.engine.category.CategoryInferenceResult
typealias CategoryMatchingType = com.subhashrelangi.arctrackr.engine.category.CategoryMatchingType
typealias RulePriority = com.subhashrelangi.arctrackr.engine.category.RulePriority
typealias CategoryInferenceRule = com.subhashrelangi.arctrackr.engine.category.CategoryInferenceRule
typealias CategoryManager = com.subhashrelangi.arctrackr.engine.category.CategoryManager
typealias CategoryRuleManager = com.subhashrelangi.arctrackr.engine.category.CategoryRuleManager
typealias BuiltInInferenceRules = com.subhashrelangi.arctrackr.engine.category.BuiltInInferenceRules
typealias MerchantAliasManager = com.subhashrelangi.arctrackr.engine.category.MerchantAliasManager
typealias MerchantNormalizer = com.subhashrelangi.arctrackr.engine.category.MerchantNormalizer
typealias PreviewChangeStatus = com.subhashrelangi.arctrackr.engine.category.PreviewChangeStatus
typealias HistoricalReassignmentPreviewItem = com.subhashrelangi.arctrackr.engine.category.HistoricalReassignmentPreviewItem
typealias HistoricalRulePreviewResult = com.subhashrelangi.arctrackr.engine.category.HistoricalRulePreviewResult
typealias BulkReassignmentResult = com.subhashrelangi.arctrackr.engine.category.BulkReassignmentResult
typealias HistoricalRuleApplier = com.subhashrelangi.arctrackr.engine.category.HistoricalRuleApplier
