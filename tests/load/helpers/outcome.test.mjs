import assert from 'node:assert/strict';
import { outcome } from './outcome.js';

const allowed = ['PURCHASE_LIMIT_EXCEEDED'];
for (const [status,code,ok,result] of [
  [200,null,true,'success'], [200,null,false,'technical'],
  [409,allowed[0],false,'business'], [409,'OTHER',false,'technical'],
  [429,'RATE_LIMITED',false,'rateLimit'], [429,'OTHER',false,'technical'],
  [503,'CAPACITY_REJECTED',false,'capacity'], [503,'OTHER',false,'technical'],
  [500,'CAPACITY_REJECTED',false,'technical'], [0,null,false,'technical']
]) assert.equal(outcome(status, code, allowed, ok),result);
console.log('PASS status, body and error-code classification');
