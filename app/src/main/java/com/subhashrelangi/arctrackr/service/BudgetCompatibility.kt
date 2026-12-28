package com.subhashrelangi.arctrackr.service

/**
 * Backward-compatibility shims mapping legacy service package references
 * to the segregated [com.subhashrelangi.arctrackr.engine.budget] domain module.
 */
typealias BudgetManager = com.subhashrelangi.arctrackr.engine.budget.BudgetManager
typealias BudgetAlertNotifier = com.subhashrelangi.arctrackr.engine.budget.BudgetAlertNotifier
typealias AndroidBudgetAlertNotifier = com.subhashrelangi.arctrackr.engine.budget.AndroidBudgetAlertNotifier
