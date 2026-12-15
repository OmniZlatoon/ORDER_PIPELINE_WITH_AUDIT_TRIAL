import { AlertCircle, ArrowUpRight, Ban, Loader2 } from 'lucide-react';
import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { cancelPendingOrder, resumePendingOrder } from '../api/orderApi';

export default function PendingOrderActions({ order, onUpdated }) {
  const navigate = useNavigate();
  const [action, setAction] = useState(null);
  const [error, setError] = useState(null);

  if (String(order?.paymentStatus || '').toUpperCase() !== 'PENDING') {
    return null;
  }

  const handleResume = async () => {
    setAction('resume');
    setError(null);
    try {
      const currentOrder = await resumePendingOrder(order.orderId);
      onUpdated?.(currentOrder);
      navigate(`/orders/${currentOrder.orderId}`, {
        state: { initialOrder: currentOrder },
      });
    } catch (requestError) {
      setError(requestError.response?.data?.detail || requestError.message || 'Unable to resume checkout.');
    } finally {
      setAction(null);
    }
  };

  const handleCancel = async () => {
    if (!window.confirm('Cancel this pending order? Fapshi will first prevent further payment attempts.')) {
      return;
    }

    setAction('cancel');
    setError(null);
    try {
      const updatedOrder = await cancelPendingOrder(order.orderId);
      if (String(updatedOrder.paymentStatus || '').toUpperCase() === 'SUCCESS') {
        navigate(`/orders/${updatedOrder.orderId}`, {
          state: { initialOrder: updatedOrder },
        });
        return;
      }
      onUpdated?.(updatedOrder);
    } catch (requestError) {
      setError(requestError.response?.data?.detail || requestError.message || 'Unable to cancel this order.');
    } finally {
      setAction(null);
    }
  };

  return (
    <div className="cf-stack" style={{ gap: 10 }}>
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 10 }}>
        <button
          type="button"
          className="cf-btn cf-btn-primary"
          onClick={handleResume}
          disabled={action !== null}
        >
          {action === 'resume'
            ? <Loader2 size={15} className="cf-spin" aria-hidden="true" />
            : <ArrowUpRight size={15} aria-hidden="true" />}
          <span>Proceed to Checkout</span>
        </button>
        <button
          type="button"
          className="cf-btn cf-btn-secondary"
          onClick={handleCancel}
          disabled={action !== null}
        >
          {action === 'cancel'
            ? <Loader2 size={15} className="cf-spin" aria-hidden="true" />
            : <Ban size={15} aria-hidden="true" />}
          <span>Cancel Order</span>
        </button>
      </div>
      {error ? (
        <p className="cf-field-error" role="alert">
          <AlertCircle size={15} aria-hidden="true" /> {error}
        </p>
      ) : null}
    </div>
  );
}
