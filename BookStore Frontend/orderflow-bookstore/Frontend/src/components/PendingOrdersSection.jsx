import { AlertCircle, Clock, Eye, Loader2 } from 'lucide-react';
import { useCallback, useEffect, useState } from 'react';
import { fetchPendingOrders } from '../api/orderApi';
import PendingOrderActions from './PendingOrderActions';

function formatAmount(amount) {
  const value = Number(amount);
  return Number.isFinite(value)
    ? `USD ${value.toFixed(2)}`
    : 'Amount unavailable';
}

export default function PendingOrdersSection() {
  const [orders, setOrders] = useState([]);
  const [page, setPage] = useState(0);
  const [hasMore, setHasMore] = useState(false);
  const [hasPendingTransactions, setHasPendingTransactions] = useState(false);
  const [expanded, setExpanded] = useState(false);
  const [loading, setLoading] = useState(true);
  const [loadingMore, setLoadingMore] = useState(false);
  const [error, setError] = useState(null);

  const loadPage = useCallback(async (pageToLoad, append = false) => {
    if (append) {
      setLoadingMore(true);
    } else {
      setLoading(true);
    }
    setError(null);
    try {
      const result = await fetchPendingOrders(pageToLoad);
      setOrders((current) => append ? [...current, ...result.orders] : result.orders);
      setPage(result.page);
      setHasMore(result.hasMore);
      setHasPendingTransactions(result.hasPendingTransactions);
    } catch (requestError) {
      setError(requestError.response?.data?.detail
        || requestError.message
        || 'Unable to check for pending orders.');
    } finally {
      setLoading(false);
      setLoadingMore(false);
    }
  }, []);

  useEffect(() => {
    loadPage(0);
  }, [loadPage]);

  useEffect(() => {
    const refreshWhenVisible = () => {
      if (document.visibilityState === 'visible') {
        loadPage(0);
      }
    };
    window.addEventListener('focus', refreshWhenVisible);
    return () => window.removeEventListener('focus', refreshWhenVisible);
  }, [loadPage]);

  const refresh = () => loadPage(0);

  if (loading && orders.length === 0) {
    return (
      <div className="cf-alert cf-alert-info" role="status" style={{ marginBottom: 20 }}>
        <Loader2 size={18} className="cf-spin" aria-hidden="true" />
        <span>Checking for pending transactions...</span>
      </div>
    );
  }

  if (error && orders.length === 0) {
    return (
      <div className="cf-alert cf-alert-error" role="alert" style={{ marginBottom: 20 }}>
        <AlertCircle size={18} aria-hidden="true" />
        <span>{error}</span>
        <button type="button" className="cf-btn cf-btn-secondary" onClick={refresh}>Retry</button>
      </div>
    );
  }

  if (!hasPendingTransactions && orders.length === 0) {
    return null;
  }

  return (
    <section className="cf-stack" aria-label="Pending orders" style={{ marginBottom: 22 }}>
      <div className="cf-alert cf-alert-info" role="status" style={{ marginBottom: 0 }}>
        <div className="cf-alert-content">
          <Clock size={20} aria-hidden="true" />
          <div style={{ flex: 1 }}>
            <p className="cf-alert-title">
              {orders.length === 1 && !hasMore
                ? 'You have a pending transaction'
                : 'You have pending transactions'}
            </p>
            <p className="cf-alert-text">
              Continue checkout or cancel a pending order to move it to a final status.
            </p>
          </div>
          <button
            type="button"
            className="cf-btn cf-btn-primary"
            onClick={() => setExpanded((value) => !value)}
            aria-expanded={expanded}
          >
            <Eye size={15} aria-hidden="true" />
            <span>{expanded ? 'Hide Pending Orders' : 'View Pending Orders'}</span>
          </button>
        </div>
      </div>

      {expanded ? (
        <div className="cf-stack">
          {error ? (
            <div className="cf-alert cf-alert-error" role="alert">
              <AlertCircle size={18} aria-hidden="true" />
              <span>{error}</span>
            </div>
          ) : null}
          {orders.map((order) => (
            <article key={order.orderId} className="cf-card">
              <div className="cf-tracking-overview-top">
                <div>
                  <div className="cf-meta-line">
                    <span className="cf-mono">Order #{order.orderId}</span>
                    <span aria-hidden="true">·</span>
                    <span className="cf-mono">{order.orderReference}</span>
                  </div>
                  <h3 className="cf-section-title">Payment awaiting completion</h3>
                  <p className="cf-section-desc">
                    Placed {order.createdAt ? new Date(order.createdAt).toLocaleString() : 'date unavailable'}
                    {' · '}{formatAmount(order.totalAmount)}
                  </p>
                </div>
                <span className="cf-badge cf-badge-warning">PENDING</span>
              </div>
              <PendingOrderActions
                order={order}
                onUpdated={() => loadPage(0)}
              />
            </article>
          ))}
          {hasMore ? (
            <div style={{ display: 'flex', justifyContent: 'center' }}>
              <button
                type="button"
                className="cf-btn cf-btn-secondary"
                onClick={() => loadPage(page + 1, true)}
                disabled={loadingMore}
              >
                {loadingMore ? <Loader2 size={15} className="cf-spin" aria-hidden="true" /> : null}
                <span>{loadingMore ? 'Loading...' : 'Load More Pending Orders'}</span>
              </button>
            </div>
          ) : null}
        </div>
      ) : null}
    </section>
  );
}
